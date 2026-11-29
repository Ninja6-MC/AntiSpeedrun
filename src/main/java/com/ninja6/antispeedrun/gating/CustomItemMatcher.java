package com.ninja6.antispeedrun.gating;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

import com.ninja6.antispeedrun.config.CustomGates;

/**
 * Recognises a custom item by its persistent data key, and names the {@code custom-gates} rule it
 * falls under.
 *
 * <p>Immutable and compiled once per configuration snapshot, like {@link ItemGateTable}. A reload
 * compiles a new matcher and publishes it with one {@code volatile} write.
 *
 * <p>Generic in the item and key types so it is tested without a server: production binds
 * {@code I} to {@code ItemStack} and {@code K} to {@code NamespacedKey} through an
 * {@link IdentityReader}; tests bind both to plain fixtures.
 *
 * <h2>Cost</h2>
 *
 * <p>{@link #matches} sits on the same paths as the material gates, and almost every item it sees
 * carries none of the configured keys. On that path it asks the reader {@link IdentityReader#has}
 * once per distinct configured key and returns the shared empty list: no allocation and no string
 * work. {@code CustomItemMatcherTest} checks that against the compiled bytecode. The value and the
 * model are read only for an item that carries a configured key.
 *
 * <h2>More than one rule</h2>
 *
 * <p>Validation guarantees that at most one rule matches an item through any one key. An item can
 * still carry two configured keys, so {@link #matches} returns every rule that matches, and a caller
 * requires the permission of each one that restricts the action. They come in key order: keys in
 * the order their first rule appears, which is document order unless rules sharing a key are split
 * up. Callers check all of them, so the order carries no meaning.
 *
 * @param <I> the item type
 * @param <K> the persistent data key type
 */
public final class CustomItemMatcher<I, K> {

    /**
     * Reads the identity of an item. Implementations must not allocate in {@link #has}, which runs
     * for every item the matcher sees.
     *
     * @param <I> the item type
     * @param <K> the persistent data key type
     */
    public interface IdentityReader<I, K> {

        /** Whether {@code item} carries {@code key} in its persistent data, with a value of any type. */
        boolean has(I item, K key);

        /** The string {@code item} holds under {@code key}, or null when absent or not a string. */
        String stringValue(I item, K key);

        /** The item's {@code item_model} as {@code namespace:path}, or null when it has none. */
        String itemModel(I item);
    }

    private final IdentityReader<I, K> reader;
    private final Object[] keys;
    private final Group[] groups;

    private CustomItemMatcher(IdentityReader<I, K> reader, Object[] keys, Group[] groups) {
        this.reader = reader;
        this.keys = keys;
        this.groups = groups;
    }

    /**
     * Compiles {@code gates}. A disabled section compiles to a matcher that matches nothing.
     *
     * @param gates  the parsed and validated section
     * @param keyOf  turns a validated {@code namespace:key} into the reader's key type; production
     *               passes {@code NamespacedKey::fromString}
     * @param reader reads an item's identity
     */
    public static <I, K> CustomItemMatcher<I, K> compile(CustomGates gates, Function<String, K> keyOf,
            IdentityReader<I, K> reader) {
        Objects.requireNonNull(gates, "gates");
        Objects.requireNonNull(keyOf, "keyOf");
        Objects.requireNonNull(reader, "reader");
        Map<String, List<CustomGates.Rule>> byKey = new LinkedHashMap<>();
        if (gates.enabled()) {
            for (CustomGates.Rule rule : gates.rules()) {
                byKey.computeIfAbsent(rule.pdcKey(), key -> new ArrayList<>()).add(rule);
            }
        }
        Object[] keys = new Object[byKey.size()];
        Group[] groups = new Group[byKey.size()];
        int i = 0;
        for (Map.Entry<String, List<CustomGates.Rule>> entry : byKey.entrySet()) {
            keys[i] = Objects.requireNonNull(keyOf.apply(entry.getKey()),
                    () -> "no key for " + entry.getKey());
            groups[i] = new Group(entry.getValue());
            i++;
        }
        return new CustomItemMatcher<>(reader, keys, groups);
    }

    /**
     * Every rule {@code item} matches, in key order; the shared empty list when it matches
     * none. Never null. {@code item} must not be null; what counts as no item is the caller's call.
     */
    @SuppressWarnings("unchecked")
    public List<CustomGates.Rule> matches(I item) {
        Object[] configured = keys;
        for (int i = 0; i < configured.length; i++) {
            if (reader.has(item, (K) configured[i])) {
                return collect(item, i);
            }
        }
        return List.of();
    }

    /** Whether any rule can match: false when the section is disabled or declares no rules. */
    public boolean isEmpty() {
        return keys.length == 0;
    }

    /** The rare path: {@code item} carries the key at {@code first}, and maybe later ones too. */
    @SuppressWarnings("unchecked")
    private List<CustomGates.Rule> collect(I item, int first) {
        boolean modelRead = false;
        String model = null;
        CustomGates.Rule only = null;
        List<CustomGates.Rule> several = null;
        for (int i = first; i < keys.length; i++) {
            K key = (K) keys[i];
            if (i > first && !reader.has(item, key)) {
                continue;
            }
            Group group = groups[i];
            String value = group.readsValue ? reader.stringValue(item, key) : null;
            if (group.readsModel && !modelRead) {
                model = reader.itemModel(item);
                modelRead = true;
            }
            CustomGates.Rule rule = group.find(value, model);
            if (rule == null) {
                continue;
            }
            if (only == null) {
                only = rule;
            } else {
                if (several == null) {
                    several = new ArrayList<>();
                    several.add(only);
                }
                several.add(rule);
            }
        }
        if (several != null) {
            return List.copyOf(several);
        }
        return only == null ? List.of() : List.of(only);
    }

    /** The rules that share one key, with what they need read off the item. */
    private static final class Group {

        private final CustomGates.Rule[] rules;
        private final boolean readsValue;
        private final boolean readsModel;

        Group(List<CustomGates.Rule> rules) {
            this.rules = rules.toArray(new CustomGates.Rule[0]);
            this.readsValue = rules.stream().anyMatch(rule -> rule.pdcValue().isPresent());
            this.readsModel = rules.stream().anyMatch(rule -> rule.itemModel().isPresent());
        }

        /** The rule the value and model select; validation leaves at most one. */
        CustomGates.Rule find(String value, String model) {
            for (CustomGates.Rule rule : rules) {
                if (rule.pdcValue().isPresent() && !rule.pdcValue().get().equals(value)) {
                    continue;
                }
                if (rule.itemModel().isPresent() && !rule.itemModel().get().equals(model)) {
                    continue;
                }
                return rule;
            }
            return null;
        }
    }
}
