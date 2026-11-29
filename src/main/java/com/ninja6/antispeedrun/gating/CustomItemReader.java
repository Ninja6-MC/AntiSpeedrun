package com.ninja6.antispeedrun.gating;

import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Predicate;

import org.bukkit.NamespacedKey;
import org.bukkit.inventory.ItemStack;
import org.bukkit.permissions.Permissible;
import org.bukkit.persistence.PersistentDataType;

import com.ninja6.antispeedrun.config.CustomGates;

import io.papermc.paper.datacomponent.DataComponentTypes;
import io.papermc.paper.datacomponent.item.BundleContents;
import io.papermc.paper.datacomponent.item.ItemContainerContents;
import net.kyori.adventure.key.Key;

/**
 * The Paper side of {@link CustomItemMatcher}: reads an {@link ItemStack}'s persistent data and
 * {@code item_model}, and answers which {@code custom-gates} rule refuses a player an action.
 *
 * <p>Compiled once per configuration snapshot. {@link #forGates} keeps the last compiled reader and
 * returns it while the snapshot's {@link CustomGates} is the same instance, so a listener asks for
 * it on every event and only the first event after a reload pays for the compile.
 *
 * <h2>Cost</h2>
 *
 * <p>A plain stack, one with no components beyond its material's defaults, is answered by
 * {@link ItemStack#hasItemMeta()} before any persistent data is read. Contents are only walked when
 * the section has rules, and only for a stack that carries {@code bundle_contents} or
 * {@code container}.
 *
 * <h2>Permissions</h2>
 *
 * <p>An item that matches two rules needs both permissions. {@link #BYPASS_PERMISSION} waives every
 * rule; it is separate from {@code antispeedrun.bypass.items}, and a temporary {@code /asr bypass}
 * grant does not waive these rules, because they are permission gates rather than progression.
 */
public final class CustomItemReader {

    /** Waives every {@code custom-gates} rule, as {@code plugin.yml} declares it. */
    public static final String BYPASS_PERMISSION = "antispeedrun.bypass.custom";

    /**
     * How many levels of storage inside an item are inspected: a bundle in a shulker box in a
     * bundle is three. Deeper contents are not read, so the walk stays bounded on any stack.
     */
    public static final int MAX_NESTING = 4;

    /** Reads persistent data and {@code item_model} off a real stack. */
    public static final CustomItemMatcher.IdentityReader<ItemStack, NamespacedKey> IDENTITY =
            new CustomItemMatcher.IdentityReader<>() {

                @Override
                public boolean has(ItemStack item, NamespacedKey key) {
                    return item.hasItemMeta() && item.getPersistentDataContainer().has(key);
                }

                @Override
                public String stringValue(ItemStack item, NamespacedKey key) {
                    var data = item.getPersistentDataContainer();
                    return data.has(key, PersistentDataType.STRING)
                            ? data.get(key, PersistentDataType.STRING) : null;
                }

                @Override
                public String itemModel(ItemStack item) {
                    Key model = item.getData(DataComponentTypes.ITEM_MODEL);
                    return model == null ? null : model.asString();
                }
            };

    private static final CustomItemReader DISABLED = compile(CustomGates.DISABLED);

    private static volatile CustomItemReader last = DISABLED;

    private final CustomGates gates;
    private final CustomItemMatcher<ItemStack, NamespacedKey> matcher;

    private CustomItemReader(CustomGates gates, CustomItemMatcher<ItemStack, NamespacedKey> matcher) {
        this.gates = gates;
        this.matcher = matcher;
    }

    /** Compiles {@code gates}. A disabled section compiles to a reader that refuses nothing. */
    public static CustomItemReader compile(CustomGates gates) {
        Objects.requireNonNull(gates, "gates");
        return new CustomItemReader(gates,
                CustomItemMatcher.compile(gates, NamespacedKey::fromString, IDENTITY));
    }

    /**
     * The reader for {@code gates}, compiled on first use and kept while the live configuration
     * holds the same {@link CustomGates} instance. Safe from any thread: two threads that race
     * after a reload both compile, and either result is correct.
     */
    public static CustomItemReader forGates(CustomGates gates) {
        CustomItemReader cached = last;
        if (cached.gates == gates) {
            return cached;
        }
        CustomItemReader fresh = compile(gates);
        last = fresh;
        return fresh;
    }

    /** The section this reader was compiled from. */
    public CustomGates gates() {
        return gates;
    }

    /** Whether no rule can match: the section is disabled or declares none. */
    public boolean isEmpty() {
        return matcher.isEmpty();
    }

    /** Every rule {@code item} matches; empty for null, air and any item no rule names. */
    public List<CustomGates.Rule> matches(ItemStack item) {
        if (item == null || item.isEmpty()) {
            return List.of();
        }
        return matcher.matches(item);
    }

    /**
     * The first rule that restricts {@code action} on {@code item} and whose permission
     * {@code who} lacks; null when the action is allowed. Only the item itself is read.
     */
    public CustomGates.Rule refusal(Permissible who, ItemStack item, CustomGates.Restriction action) {
        if (isEmpty()) {
            return null;
        }
        List<CustomGates.Rule> matched = matches(item);
        if (matched.isEmpty() || bypassed(who)) {
            return null;
        }
        return missingPermission(matched, action, who::hasPermission);
    }

    /**
     * As {@link #refusal}, and also for anything stored inside {@code item}: a bundle's contents
     * and a container item's contents, to {@link #MAX_NESTING} levels. An unrelated item that only
     * shares a container with a protected one is never refused by itself; the container that holds
     * the protected one is.
     */
    public CustomGates.Rule nestedRefusal(Permissible who, ItemStack item, CustomGates.Restriction action) {
        if (isEmpty() || item == null || item.isEmpty() || bypassed(who)) {
            return null;
        }
        Predicate<String> granted = who::hasPermission;
        CustomGates.Rule[] found = new CustomGates.Rule[1];
        firstNested(item, CustomItemReader::contents, MAX_NESTING, stack -> {
            List<CustomGates.Rule> matched = matches(stack);
            if (matched.isEmpty()) {
                return false;
            }
            found[0] = missingPermission(matched, action, granted);
            return found[0] != null;
        });
        return found[0];
    }

    /** Whether {@code who} holds {@link #BYPASS_PERMISSION}. */
    public static boolean bypassed(Permissible who) {
        return who.hasPermission(BYPASS_PERMISSION);
    }

    // -------------------------------------------------------------------------------------------
    // The decisions, free of Bukkit types so they are tested without a server
    // -------------------------------------------------------------------------------------------

    /**
     * The first of {@code matched} that restricts {@code action} and whose permission is not
     * {@code granted}; null when every such permission is held. An item matching two rules
     * therefore needs both.
     */
    public static CustomGates.Rule missingPermission(List<CustomGates.Rule> matched,
            CustomGates.Restriction action, Predicate<String> granted) {
        Objects.requireNonNull(action, "action");
        for (CustomGates.Rule rule : matched) {
            if (rule.restricts(action) && !granted.test(rule.permission())) {
                return rule;
            }
        }
        return null;
    }

    /**
     * Whether {@code item}, or anything nested in it up to {@code depth} levels down, satisfies
     * {@code test}. The item itself is level zero; {@code contents} answers what one level holds,
     * empty for an item that stores nothing.
     */
    public static <I> boolean firstNested(I item, Function<I, List<I>> contents, int depth,
            Predicate<I> test) {
        if (test.test(item)) {
            return true;
        }
        if (depth <= 0) {
            return false;
        }
        for (I inside : contents.apply(item)) {
            if (inside != null && firstNested(inside, contents, depth - 1, test)) {
                return true;
            }
        }
        return false;
    }

    /** What a bundle or a container item holds; empty for anything else. */
    private static List<ItemStack> contents(ItemStack item) {
        if (!item.hasItemMeta()) {
            return List.of();
        }
        BundleContents bundle = item.getData(DataComponentTypes.BUNDLE_CONTENTS);
        if (bundle != null) {
            return bundle.contents();
        }
        ItemContainerContents container = item.getData(DataComponentTypes.CONTAINER);
        return container == null ? List.of() : container.contents();
    }
}
