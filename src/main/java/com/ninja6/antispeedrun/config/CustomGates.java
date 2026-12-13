package com.ninja6.antispeedrun.config;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

import com.ninja6.antispeedrun.logging.LogLine;

/**
 * The {@code custom-gates} section: permission gates for custom items and blocks, identified by a
 * persistent data key rather than by material.
 *
 * <p>A top-level section rather than a part of {@code item-progression}, because it is a separate
 * gate with a separate switch. {@code item-progression.enabled: false} turns every material tier
 * off, and must not also turn off a permission gate the operator configured independently of
 * advancements; the rules here also cover placed blocks, which are not items; and they have their
 * own bypass node, {@code antispeedrun.bypass.custom}, rather than {@code antispeedrun.bypass.items}.
 *
 * <h2>Validation</h2>
 *
 * <p>Every problem in the section is collected, and they are reported together in one message that
 * names each offending rule: a missing or malformed {@code pdc-key}, a malformed {@code item-model},
 * a blank {@code pdc-value}, a missing or blank {@code permission}, an unknown or empty
 * {@code restrict} entry, a value YAML did not read as a string, and two rules that match the same
 * item. While the section is enabled that
 * is an {@link UnenforceableGateException}, the same arm as an unresolvable advancement: on a reload
 * the running configuration stays live, and at startup the plugin does not enable, because falling
 * back to {@link PluginConfig#defaults()} would switch every custom gate off. While it is disabled
 * the same problems are warnings, as for every other gate that is switched off, and no rule is kept.
 *
 * @param enabled whether custom gates apply; default {@code false}, and {@code false} when the
 *                section is absent
 * @param rules   the configured rules in document order; empty when the section has a problem
 * @param rejectionMessage MiniMessage shown when a rule refuses a player; {@code {ITEM}} is the
 *                item's name and {@code {ACTION}} what was refused
 */
public record CustomGates(boolean enabled, List<Rule> rules, String rejectionMessage) {

    /** The shipped {@code rejection-message}. */
    public static final String DEFAULT_REJECTION =
            "<red>🔒 You do not have permission to {ACTION} <yellow>{ITEM}<red>.";

    /** The section as it reads when absent from {@code config.yml}. */
    public static final CustomGates DISABLED = new CustomGates(false, List.of());

    /** The namespace an {@code item-model} without one is read in, as the game itself does. */
    static final String DEFAULT_MODEL_NAMESPACE = "minecraft";

    /**
     * A {@code NamespacedKey} as {@code NamespacedKey.fromString} accepts it, with the namespace
     * required. A persistent data key always carries the namespace of the plugin that wrote it, so a
     * key written without one is a mistake rather than shorthand for {@code minecraft:}.
     */
    private static final Pattern PDC_KEY = Pattern.compile("[a-z0-9._-]+:[a-z0-9/._-]+");

    /** A resource location, namespace optional, as the {@code item_model} component holds it. */
    private static final Pattern MODEL_ID = Pattern.compile("(?:[a-z0-9._-]+:)?[a-z0-9/._-]+");

    /** How much of an operator's value a problem quotes. */
    private static final int QUOTED_CHARS = 120;

    public CustomGates {
        rules = List.copyOf(rules);
        Objects.requireNonNull(rejectionMessage, "rejectionMessage");
    }

    /** A section with the shipped {@link #DEFAULT_REJECTION}. */
    public CustomGates(boolean enabled, List<Rule> rules) {
        this(enabled, rules, DEFAULT_REJECTION);
    }

    /** The action a rule can restrict. Each listener that enforces one names it here. */
    public enum Restriction {
        /** Picking the item up from the ground. */
        PICKUP,
        /** Taking the item out of a container a player has open. */
        WITHDRAW,
        /** Using the item: interacting with it in hand. */
        USE,
        /** Placing the item as a block. */
        PLACE,
        /** Breaking a placed block recorded under the rule. */
        BREAK;

        /** The spelling {@code restrict} uses for this action. */
        public String configName() {
            return name().toLowerCase(Locale.ROOT);
        }

        static Optional<Restriction> fromConfig(String value) {
            String normalised = value.trim().toUpperCase(Locale.ROOT);
            for (Restriction restriction : values()) {
                if (restriction.name().equals(normalised)) {
                    return Optional.of(restriction);
                }
            }
            return Optional.empty();
        }
    }

    /**
     * One custom gate, exactly as configured.
     *
     * @param id           the key under {@code custom-gates.rules}; names the rule in every message
     * @param pdcKey       the persistent data key, {@code namespace:key}, lower case
     * @param pdcValue     the string the key must hold, or empty to match any value of any type
     * @param itemModel    the {@code item_model} the item must carry, {@code namespace:path} with
     *                     the namespace filled in, or empty to match any model
     * @param permission   the permission a player needs; never blank. Holding the item never grants it
     * @param restrictions the actions this rule restricts; never empty. Default: all of them
     */
    public record Rule(String id, String pdcKey, Optional<String> pdcValue, Optional<String> itemModel,
            String permission, Set<Restriction> restrictions) {

        public Rule {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(pdcKey, "pdcKey");
            Objects.requireNonNull(pdcValue, "pdcValue");
            Objects.requireNonNull(itemModel, "itemModel");
            Objects.requireNonNull(permission, "permission");
            restrictions = Collections.unmodifiableSet(restrictions.isEmpty()
                    ? EnumSet.noneOf(Restriction.class) : EnumSet.copyOf(restrictions));
        }

        /** Whether this rule restricts {@code action}. */
        public boolean restricts(Restriction action) {
            return restrictions.contains(action);
        }

        /**
         * Whether one item can match both this rule and {@code other}: the same key, and neither
         * the value nor the model tells them apart. An absent value or model matches anything.
         */
        boolean overlaps(Rule other) {
            return pdcKey.equals(other.pdcKey)
                    && compatible(pdcValue, other.pdcValue)
                    && compatible(itemModel, other.itemModel);
        }

        private static boolean compatible(Optional<String> a, Optional<String> b) {
            return a.isEmpty() || b.isEmpty() || a.equals(b);
        }
    }

    // -------------------------------------------------------------------------------------------
    // Parsing
    // -------------------------------------------------------------------------------------------

    static CustomGates parse(ConfigReader r) throws ConfigLoadException {
        r.expect("enabled", "rules", "rejection-message");
        boolean enabled = r.bool("enabled", false);
        // Not r.string: the listener deserialises it as MiniMessage on a region thread.
        String rejection = r.miniMessage("rejection-message", DEFAULT_REJECTION);

        List<String> problems = new ArrayList<>();
        List<Rule> parsed = new ArrayList<>();
        Object rawRules = r.raw("rules");
        if (rawRules != null && !(rawRules instanceof Map<?, ?>)) {
            problems.add("rules must be a section of named rules");
        } else {
            ConfigReader rules = r.child("rules");
            for (String id : rules.keys()) {
                Rule rule = parseRule(id, rules, problems);
                if (rule != null) {
                    parsed.add(rule);
                }
            }
        }
        for (int i = 0; i < parsed.size(); i++) {
            for (int j = i + 1; j < parsed.size(); j++) {
                Rule a = parsed.get(i);
                Rule b = parsed.get(j);
                if (a.overlaps(b)) {
                    problems.add("rules \"" + quoted(a.id()) + "\" and \"" + quoted(b.id())
                            + "\" both match an item carrying " + a.pdcKey()
                            + "; give them different pdc-value or item-model values");
                }
            }
        }

        if (!problems.isEmpty()) {
            if (enabled) {
                throw new UnenforceableGateException("custom-gates: " + String.join("; ", problems)
                        + ". config.yml has NOT been applied: after a reload the configuration "
                        + "already running stays live, and at startup the plugin does not enable. "
                        + "Fix the rules named above and reload.");
            }
            for (String problem : problems) {
                r.note(problem + ". Ignored because custom-gates is disabled; enabling it with "
                        + "this unchanged will stop the load.");
            }
            return new CustomGates(false, List.of(), rejection);
        }
        if (enabled && parsed.isEmpty()) {
            r.note("enabled is true but no rules are declared, so no custom item or block is gated.");
        }
        return new CustomGates(enabled, parsed, rejection);
    }

    /** Parses one rule, recording each problem against its id. Null when any problem was found. */
    private static Rule parseRule(String id, ConfigReader rules, List<String> problems) {
        String name = "rule \"" + quoted(id) + "\"";
        if (!(rules.raw(id) instanceof Map<?, ?>)) {
            problems.add(name + " must be a section with pdc-key and permission");
            return null;
        }
        ConfigReader r = rules.child(id);
        r.expect("pdc-key", "pdc-value", "item-model", "permission", "restrict");
        int before = problems.size();

        Object rawKey = r.raw("pdc-key");
        String pdcKey = text(rawKey);
        if (rawKey != null && pdcKey == null) {
            problems.add(name + ": pdc-key " + notText(rawKey));
        } else if (pdcKey == null) {
            problems.add(name + ": pdc-key is required, as namespace:key");
        } else if (!PDC_KEY.matcher(pdcKey).matches()) {
            problems.add(name + ": pdc-key \"" + quoted(pdcKey) + "\" is not a namespace:key "
                    + "(lower case, a-z 0-9 . _ - and / in the key)");
        }

        Optional<String> pdcValue = Optional.empty();
        Object rawValue = r.raw("pdc-value");
        if (rawValue != null) {
            String value = text(rawValue);
            if (value == null) {
                problems.add(name + ": pdc-value " + notText(rawValue));
            } else if (value.isBlank()) {
                problems.add(name + ": pdc-value must be a non-blank string; remove it to match "
                        + "any value");
            } else {
                pdcValue = Optional.of(value);
            }
        }

        Optional<String> itemModel = Optional.empty();
        Object rawModel = r.raw("item-model");
        if (rawModel != null) {
            String model = text(rawModel);
            if (model == null) {
                problems.add(name + ": item-model " + notText(rawModel));
            } else if (!MODEL_ID.matcher(model).matches()) {
                problems.add(name + ": item-model \"" + quoted(String.valueOf(rawModel))
                        + "\" is not a namespace:path (lower case, a-z 0-9 . _ - /)");
            } else {
                itemModel = Optional.of(model.indexOf(':') < 0
                        ? DEFAULT_MODEL_NAMESPACE + ":" + model : model);
            }
        }

        Object rawPermission = r.raw("permission");
        String permission = text(rawPermission);
        if (rawPermission != null && permission == null) {
            problems.add(name + ": permission " + notText(rawPermission));
        } else if (permission == null || permission.isBlank()) {
            problems.add(name + ": permission is required and must not be blank");
        } else if (permission.chars().anyMatch(Character::isWhitespace)) {
            problems.add(name + ": permission \"" + quoted(permission) + "\" contains whitespace");
        }

        Set<Restriction> restrictions = EnumSet.allOf(Restriction.class);
        Object rawRestrict = r.raw("restrict");
        if (rawRestrict != null) {
            restrictions = EnumSet.noneOf(Restriction.class);
            if (!(rawRestrict instanceof List<?> entries)) {
                problems.add(name + ": restrict must be a list of " + options());
            } else {
                for (Object entry : entries) {
                    Optional<Restriction> restriction = entry instanceof String text
                            ? Restriction.fromConfig(text) : Optional.empty();
                    if (restriction.isPresent()) {
                        restrictions.add(restriction.get());
                    } else {
                        problems.add(name + ": unknown restriction \"" + quoted(String.valueOf(entry))
                                + "\"; use " + options());
                    }
                }
                if (entries.isEmpty()) {
                    problems.add(name + ": restrict is empty, so the rule gates nothing; list at "
                            + "least one of " + options() + " or remove the key to restrict all");
                }
            }
        }

        if (problems.size() > before) {
            return null;
        }
        return new Rule(id, pdcKey, pdcValue, itemModel, permission, restrictions);
    }

    /**
     * A string value, trimmed, or null for anything YAML did not read as a string. Numbers and
     * booleans are refused rather than converted: YAML has already rewritten them ({@code 007} is 7,
     * {@code yes} is true), so the text compared against the item would not be the text written, and
     * the rule would load and quietly never match.
     */
    private static String text(Object raw) {
        return raw instanceof String value ? value.trim() : null;
    }

    /** The problem for a value that is present but not a string. */
    private static String notText(Object raw) {
        String found = raw instanceof Map<?, ?> ? "a section" : raw instanceof List<?> ? "a list"
                : "\"" + quoted(String.valueOf(raw)) + "\" (" + raw.getClass().getSimpleName() + ")";
        return "must be a string, but YAML read " + found + "; put the value in quotes";
    }

    private static String options() {
        StringBuilder names = new StringBuilder();
        for (Restriction restriction : Restriction.values()) {
            names.append(names.length() == 0 ? "" : ", ").append(restriction.configName());
        }
        return names.toString();
    }

    private static String quoted(String value) {
        return LogLine.oneLine(value, QUOTED_CHARS);
    }
}
