package com.ninja6.antispeedrun.config;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import com.ninja6.antispeedrun.storage.PersonalCredit;

/**
 * An immutable, fully typed snapshot of {@code config.yml}.
 *
 * <p>Built once from a {@link ConfigSection} and never mutated. Every field is final, every nested
 * type is a record or an enum, and every collection is copied with {@code List.copyOf}, so the
 * whole graph is safely publishable to any number of Folia region threads by a single
 * {@code volatile} write. There is no setter anywhere in the graph and no mutable field is
 * reachable from a constructed instance.
 *
 * <p>Fallback policy, applied uniformly by {@link ConfigReader}: an absent key falls back silently
 * to the shipped default recorded in each accessor's javadoc below; a key of the wrong type falls
 * back to the same default and records a {@link #warnings() warning}; an unknown key is ignored
 * with a warning. A document that cannot be parsed at all is a {@link ConfigLoadException}, and so —
 * the one value-level exception, decided on #83 — is an advancement requirement the server could not
 * resolve: an unresolvable requirement is waived at runtime rather than enforced, so falling back
 * for it would publish a gate that reports itself armed and lets everyone through. See
 * {@link ConfigReader} for that policy in full.
 *
 * <p>What a rejected document costs depends on when it is rejected. On a reload it costs nothing:
 * the previous snapshot stays live, whatever the reason for the rejection, and the plugin is not
 * disabled — see {@link ConfigSnapshotHolder}. At startup there is no previous snapshot, and #91
 * split the two failures rather than treating them alike. A document naming a gate this server
 * could not enforce is an {@link UnenforceableGateException} and the plugin refuses to start on it,
 * because {@link #defaults()} <strong>declare no item tiers</strong> — landing there would run a
 * server with item gating off entirely, which is what the {@code gated-items} warning below exists
 * to say out loud. A document that cannot be parsed at all still lands on {@link #defaults()} and
 * still starts, with that warning logged. Nothing about either path is silent.
 *
 * <p>One limit on the first arm, so it is not read as wider than it is. It applies to gates that are
 * switched <em>on</em>: a bad key under {@code enabled: false}, under
 * {@code item-progression.enabled: false}, or under {@code gate-mending-trade: false} is a warning,
 * because a gate that is off gates nothing either way and a stale key in a section the operator has
 * already turned off must not refuse a boot.
 *
 * <p>#92 closed the two routes #91 left open, on the same arm: a {@code require-advancements}
 * written as a scalar where falling back leaves no requirement at all — an item tier, whose default
 * is {@code List.of()} — and {@code gate-mending-trade: true} beside a blank
 * {@code required-advancement}. A scalar under a <em>dimension</em> gate stays a warning, because
 * the shipped default there is non-empty and the gate goes on requiring something; refusing to boot
 * on a configuration that is still enforceable is the false refusal #91 was blocked over.
 *
 * <p>Values here are modelled exactly as {@code config.yml} states them. Match patterns are kept
 * as raw strings: compiling them into material sets is Task 4.2.1's job, not this type's.
 *
 * @param profile              tuning profile the server has selected; default {@link Profile#CORE}
 * @param dimensionGates       section 1, dimension progression gates
 * @param itemProgression      section 2, anti-boosting and item progression gating
 * @param trimProgression      section 3, armor trim and smithing template progression
 * @param idleReminder         section 4, idle reminder engine
 * @param progressCard         section 4a, how {@code /progress} renders its card
 * @param journeyBook          section 5, journey guide book
 * @param bossScaling          section 6, multi-dragon boss combat scaling
 * @param antiCheese           section 7, anti-cheese engine
 * @param villagerProgression  section 8, villager progression
 * @param potionProgression    the optional personal brewing gate
 * @param customGates          permission gates for custom items and blocks; off by default
 * @param warnings             every recoverable problem found while parsing; empty for a clean
 *                             load. Callers log these; they are not errors.
 *                             <p>The order is <strong>parse order, not document order</strong>,
 *                             and is deliberately left unspecified: within a section the
 *                             unknown-key sweep runs before the per-key reads, and sections are
 *                             visited in the order the parser calls them rather than the order
 *                             they appear in the file. It is, however, <em>deterministic</em> —
 *                             the same document always produces the same list in the same order —
 *                             because every backing section preserves document order for its own
 *                             keys. Nothing may depend on the order beyond that; neither backing
 *                             model carries line numbers, so a truthful document order is not
 *                             recoverable here.
 */
public record PluginConfig(
        Profile profile,
        DimensionGates dimensionGates,
        ItemProgression itemProgression,
        TrimProgression trimProgression,
        IdleReminder idleReminder,
        ProgressCard progressCard,
        JourneyBook journeyBook,
        BossScaling bossScaling,
        AntiCheese antiCheese,
        VillagerProgression villagerProgression,
        PotionProgression potionProgression,
        CustomGates customGates,
        List<String> warnings) {

    /** Canonical compact constructor: defensively copies the only collection held directly. */
    public PluginConfig {
        Objects.requireNonNull(profile, "profile");
        Objects.requireNonNull(dimensionGates, "dimensionGates");
        Objects.requireNonNull(itemProgression, "itemProgression");
        Objects.requireNonNull(trimProgression, "trimProgression");
        Objects.requireNonNull(idleReminder, "idleReminder");
        Objects.requireNonNull(progressCard, "progressCard");
        Objects.requireNonNull(journeyBook, "journeyBook");
        Objects.requireNonNull(bossScaling, "bossScaling");
        Objects.requireNonNull(antiCheese, "antiCheese");
        Objects.requireNonNull(villagerProgression, "villagerProgression");
        Objects.requireNonNull(potionProgression, "potionProgression");
        Objects.requireNonNull(customGates, "customGates");
        warnings = List.copyOf(warnings);
    }

    /** Compatibility constructor for callers that predate custom gates, which stay off. */
    public PluginConfig(Profile profile, DimensionGates dimensionGates, ItemProgression itemProgression,
                        TrimProgression trimProgression, IdleReminder idleReminder, ProgressCard progressCard,
                        JourneyBook journeyBook, BossScaling bossScaling, AntiCheese antiCheese,
                        VillagerProgression villagerProgression, PotionProgression potionProgression,
                        List<String> warnings) {
        this(profile, dimensionGates, itemProgression, trimProgression, idleReminder, progressCard,
                journeyBook, bossScaling, antiCheese, villagerProgression, potionProgression,
                CustomGates.DISABLED, warnings);
    }

    /** Compatibility constructor for callers using only the original sections. */
    public PluginConfig(Profile profile, DimensionGates dimensionGates, ItemProgression itemProgression,
                        TrimProgression trimProgression, IdleReminder idleReminder, ProgressCard progressCard,
                        JourneyBook journeyBook, BossScaling bossScaling, AntiCheese antiCheese,
                        VillagerProgression villagerProgression, List<String> warnings) {
        this(profile, dimensionGates, itemProgression, trimProgression, idleReminder, progressCard,
                journeyBook, bossScaling, antiCheese, villagerProgression,
                new PotionProgression(false, List.of("fire_resistance", "strength", "speed",
                        "invisibility", "resistance", "regeneration", "slow_falling")), warnings);
    }

    // ---------------------------------------------------------------------------------------
    // Shipped defaults. These mirror src/main/resources/config.yml exactly; PluginConfigTest
    // asserts that the shipped file and these defaults agree, so drift fails the build.
    // ---------------------------------------------------------------------------------------

    private static final String DEFAULT_NETHER_REJECTION =
            "<red>🔒 The Nether is locked! <yellow>Mine iron ore<red> and smelt it in a furnace "
                    + "<yellow>you loaded yourself<red>. Type <gold>/progress";
    private static final String DEFAULT_END_REJECTION =
            "<red>🔒 The End is sealed! <yellow>Mine diamond ore<red>, find a <yellow>Nether "
                    + "Fortress<red> and <yellow>kill a Blaze<red> yourself first. Type <gold>/progress";
    private static final String DEFAULT_ITEM_REJECTION =
            "<red>🔒 You cannot pick up <yellow>{ITEM}<red>! Requires: <gold>{REQUIREMENT}";
    private static final String DEFAULT_EARLY_EYE_REJECTION =
            "<red>🔒 Your Eye of Ender will not fly yet! Find a <yellow>Nether Fortress<red> "
                    + "first. Type <gold>/progress";
    private static final String DEFAULT_MENDING_HINT = "Cure a Zombie Villager (Zombie Doctor)";
    private static final String DEFAULT_MENDING_ADVANCEMENT =
            "minecraft:story/cure_zombie_villager";
    private static final String DEFAULT_IDLE_MESSAGE =
            "<yellow>💡 Next Goal: <white>{NEXT_STEP} <gray>(Run <gold>/progress<gray>)";

    /**
     * The feedback key section 8's Mending gate throttles under, mirroring
     * {@code MendingTradeRules.FEEDBACK_KEY}.
     *
     * <p>Stated here rather than imported because {@code config} does not depend on
     * {@code listeners} and must not start to. {@code MendingTradeRulesTest} asserts the two agree.
     */
    public static final String MENDING_FEEDBACK_KEY = "villager:mending";

    /**
     * The character a tier id is asked not to contain, because ids containing it are reserved for
     * feedback keys that are not tiers.
     *
     * <p>Advisory: {@link #warnOnReservedTierId} says why a tier that ignores it is warned about
     * rather than refused.
     */
    public static final char RESERVED_TIER_ID_CHAR = ':';

    /** The top-level key that carries the schema version of {@code config.yml}. */
    public static final String VERSION_KEY = "config-version";

    /**
     * The schema version this build reads and writes. A file with no {@link #VERSION_KEY} is the
     * pre-versioning shape and is migrated forward to this by {@code ConfigMigrator} before it is
     * parsed; a file with a higher one was written by a newer build and is refused.
     */
    public static final int CONFIG_VERSION = 2;

    /**
     * Refuses a {@code config-version} this build cannot read. An absent key is accepted: it is the
     * pre-versioning shape, which the migrator upgrades, and the empty document the defaults are
     * parsed from.
     */
    private static void checkVersion(ConfigSection root) throws ConfigVersionException {
        Object declared = root.get(VERSION_KEY);
        if (declared == null && !root.contains(VERSION_KEY)) {
            return;
        }
        if (!(declared instanceof Integer || declared instanceof Long) || ((Number) declared).longValue() < 1) {
            throw new ConfigVersionException(VERSION_KEY + " must be a whole number of at least 1, but "
                    + "found " + declared + ". Restore the value the plugin wrote, or remove the key "
                    + "to have the file treated as the oldest supported shape.");
        }
        if (((Number) declared).longValue() > CONFIG_VERSION) {
            throw new ConfigVersionException("config.yml has " + VERSION_KEY + ": " + declared
                    + ", but this build of AntiSpeedrun only reads versions up to " + CONFIG_VERSION
                    + ". It was written by a newer version. Install that version, or restore a config.yml "
                    + "from backups/ that this build can read.");
        }
    }

    /**
     * Parses a complete snapshot from {@code root}.
     *
     * @param root the document root; {@code MapConfigSection.EMPTY} yields {@link #defaults()}
     * @throws ConfigLoadException if the document root is unusable
     */
    public static PluginConfig from(ConfigSection root) throws ConfigLoadException {
        if (root == null) {
            throw new ConfigLoadException("config.yml has no root mapping");
        }
        checkVersion(root);
        List<String> warnings = new ArrayList<>();
        ConfigReader r = new ConfigReader(root, "", warnings);
        r.expect(VERSION_KEY, "profile", "dimension-gates", "item-progression", "trim-progression",
                "idle-reminder", "progress-card", "journey-book", "boss-scaling", "anti-cheese",
                "villager-progression", "potion-progression", "custom-gates");

        Profile profile = r.enumValue("profile", Profile.class, Profile.CORE);
        DimensionGates dimensionGates = parseDimensionGates(r.child("dimension-gates"));
        ItemProgression itemProgression = parseItemProgression(r.child("item-progression"));
        TrimProgression trimProgression = parseTrimProgression(r.child("trim-progression"));
        IdleReminder idleReminder = parseIdleReminder(r.child("idle-reminder"));
        ProgressCard progressCard = parseProgressCard(r.child("progress-card"));
        JourneyBook journeyBook = parseJourneyBook(r.child("journey-book"));
        BossScaling bossScaling = parseBossScaling(r.child("boss-scaling"));
        AntiCheese antiCheese = parseAntiCheese(r.child("anti-cheese"));
        VillagerProgression villagerProgression =
                parseVillagerProgression(r.child("villager-progression"));
        // Reads three sections, so it runs once all of them are parsed.
        warnings.addAll(PossessionAdvancements.uncreditedWarnings(
                dimensionGates, itemProgression, villagerProgression));

        return new PluginConfig(profile, dimensionGates, itemProgression, trimProgression,
                idleReminder, progressCard, journeyBook, bossScaling, antiCheese,
                villagerProgression, parsePotionProgression(r.child("potion-progression")),
                CustomGates.parse(r.child("custom-gates")), warnings);
    }

    /**
     * The shipped defaults, as parsed from an empty document. Used as the startup fallback when
     * {@code config.yml} cannot be read at all, so the plugin runs on known-good values rather
     * than being disabled.
     *
     * <p>This is deliberately <strong>not</strong> {@link #isClean() clean}: {@code gated-items}
     * has no code-level default, so the defaults gate no items at all, and that warning is what
     * makes the fallback state visible in the log instead of silent. Duplicating the shipped tier
     * table as Java literals would remove the warning at the price of a second copy to drift.
     */
    public static PluginConfig defaults() {
        try {
            return from(MapConfigSection.EMPTY);
        } catch (ConfigLoadException impossible) {
            throw new IllegalStateException("the empty document must always parse", impossible);
        }
    }

    /** Whether this snapshot parsed without any recoverable problem. */
    public boolean isClean() {
        return warnings.isEmpty();
    }

    // ---------------------------------------------------------------------------------------
    // Section 1 - dimension gates
    // ---------------------------------------------------------------------------------------

    private static DimensionGates parseDimensionGates(ConfigReader r) throws ConfigLoadException {
        r.expect("nether", "the_end", "gate-plugin-teleports");
        return new DimensionGates(
                parseDimensionGate(r.child("nether"), List.of("minecraft:story/smelt_iron"),
                        DEFAULT_NETHER_REJECTION),
                parseDimensionGate(r.child("the_end"),
                        List.of("minecraft:story/mine_diamond",
                                "minecraft:nether/obtain_blaze_rod",
                                "minecraft:nether/find_fortress"),
                        DEFAULT_END_REJECTION), r.bool("gate-plugin-teleports", true));
    }

    private static DimensionGate parseDimensionGate(ConfigReader r, List<String> defaultAdvancements,
                                                    String defaultRejection)
            throws ConfigLoadException {
        r.expect("enabled", "require-playtime-hours", "require-account-age-days",
                "require-advancements", "rejection-message");
        // Read first, and handed to the key reader: a disabled gate admits everyone and says so,
        // so a key it names is not gating this server would fail to enforce and must not be able
        // to refuse a boot. See ConfigReader#advancementKeys(String, List, boolean).
        boolean enabled = r.bool("enabled", true);
        return new DimensionGate(
                enabled,
                r.decimal("require-playtime-hours", 0.0D),
                r.integer("require-account-age-days", 0),
                r.advancementKeys("require-advancements", defaultAdvancements, enabled),
                // Not r.string: ProgressionGateListener deserialises this as MiniMessage on a region
                // thread on every refused entry. See ConfigReader#miniMessage for why a rejection
                // message warns and falls back rather than refusing the boot.
                r.miniMessage("rejection-message", defaultRejection));
    }

    // ---------------------------------------------------------------------------------------
    // Section 2 - item progression
    // ---------------------------------------------------------------------------------------

    private static ItemProgression parseItemProgression(ConfigReader r) throws ConfigLoadException {
        r.expect("enabled", "drop-recall-enabled", "gate-dispensers", "gate-nested-bundles",
                "feedback-cooldown-seconds", "rejection-message", "require-personal-credit",
                "count-structure-loot", "personal-credit-scope", "require-elytra-collection", "require-shulker-collection",
                "gate-shulker-boxes", "gated-items");

        // Read before the tiers, and handed to each of them: item-progression.enabled: false gates
        // no item at all, so a key a tier names under it is not gating this server would fail to
        // enforce and must not be able to refuse a boot.
        boolean enabled = r.bool("enabled", true);

        ConfigReader tiers = r.child("gated-items");
        List<ItemTier> parsed = new ArrayList<>();
        for (String id : tiers.keys()) {
            warnOnReservedTierId(id, tiers);
            parsed.add(parseItemTier(id, tiers.child(id), enabled));
        }

        boolean elytraCollection = r.bool("require-elytra-collection", false);
        boolean shulkerCollection = r.bool("require-shulker-collection", false);
        if (enabled && parsed.isEmpty() && !elytraCollection && !shulkerCollection) {
            // gated-items is the one section with no code-level default, so this combination is
            // exactly what defaults() produces -- and defaults() is the startup fallback when
            // config.yml cannot be parsed. Without this line a single YAML typo would leave every
            // dimension gate and anti-cheese rule working while every item gate was silently
            // inert, with nothing in the log saying so.
            r.note("gated-items declares no tiers while enabled is true, so NO item is gated. "
                    + "Item progression is effectively off. This is also what the built-in "
                    + "defaults produce, so check whether config.yml failed to load.");
        }

        return new ItemProgression(
                enabled,
                r.bool("drop-recall-enabled", true),
                r.bool("gate-dispensers", true),
                r.bool("gate-nested-bundles", true),
                r.atLeast("feedback-cooldown-seconds", 3, 0),
                // Not r.string, for the same reason as a dimension gate's rejection-message:
                // ItemProgressionListener deserialises it as MiniMessage on a region thread.
                r.miniMessage("rejection-message", DEFAULT_ITEM_REJECTION),
                parsed,
                r.bool("require-personal-credit", true),
                r.bool("count-structure-loot", true),
                r.enumValue("personal-credit-scope", CreditScope.class, CreditScope.ALL),
                elytraCollection, shulkerCollection, r.bool("gate-shulker-boxes", false));
    }

    /**
     * Warns about a tier id containing {@link #RESERVED_TIER_ID_CHAR}.
     *
     * <p>A warning and never fatal. Such a tier gates exactly the items it names — the character
     * costs nothing at the gate itself — so refusing the boot would trade every gate in the file for
     * a cosmetic defect, which is the inverse of what {@link UnenforceableGateException} exists to
     * prevent. What it does cost is the feedback throttle: the item gate keys its action bar line
     * per tier id and section 8's Mending gate shares that map under
     * {@link #MENDING_FEEDBACK_KEY}, so a tier named exactly that suppresses one of the two refusal
     * lines while the other's cooldown runs. The whole character class is named rather than that one
     * id because the reservation is what keeps the two namespaces separable at all, and no shipped
     * tier id contains a colon.
     */
    private static void warnOnReservedTierId(String id, ConfigReader tiers) {
        if (id.indexOf(RESERVED_TIER_ID_CHAR) < 0) {
            return;
        }
        tiers.note("tier id \"" + id + "\" contains '" + RESERVED_TIER_ID_CHAR + "', which is not "
                + "recommended: the item gate throttles its action bar line under the tier id and "
                + "section 8's Mending gate shares that map under \"" + MENDING_FEEDBACK_KEY
                + "\". The tier still gates every item it names, but a tier id colliding with that "
                + "key silently suppresses one of the two refusal messages while the other's "
                + "feedback-cooldown-seconds is running. Rename the tier to something without a "
                + "colon.");
    }

    private static ItemTier parseItemTier(String id, ConfigReader r, boolean enforced)
            throws ConfigLoadException {
        r.expect("match-patterns", "exclude-materials", "items", "require-advancements", "require-credits",
                "require-playtime-hours", "require-account-age-days", "hint");
        return new ItemTier(
                id,
                r.strings("match-patterns", List.of()),
                r.strings("exclude-materials", List.of()),
                r.strings("items", List.of()),
                r.advancementKeys("require-advancements", List.of(), enforced),
                r.creditIds("require-credits", enforced),
                r.decimal("require-playtime-hours", 0.0D),
                r.integer("require-account-age-days", 0),
                // Interpolated into the item rejection line with its tags escaped, which does not
                // neutralise a legacy formatting code; see ConfigReader#miniMessage.
                r.miniMessage("hint", ""));
    }

    // ---------------------------------------------------------------------------------------
    // Sections 3 to 8
    // ---------------------------------------------------------------------------------------

    private static TrimProgression parseTrimProgression(ConfigReader r) {
        r.expect("enabled", "gate-natural-trim-chests", "block-unearned-template-duplication",
                "block-unearned-smithing", "block-wearing-unearned-trims");
        return new TrimProgression(
                r.bool("enabled", true),
                r.bool("gate-natural-trim-chests", false),
                r.bool("block-unearned-template-duplication", true),
                r.bool("block-unearned-smithing", true),
                r.bool("block-wearing-unearned-trims", true));
    }

    private static IdleReminder parseIdleReminder(ConfigReader r) {
        r.expect("enabled", "stand-still-seconds", "cooldown-minutes", "display-duration-seconds",
                "display-type", "message");
        return new IdleReminder(
                r.bool("enabled", true),
                r.atLeast("stand-still-seconds", 15, 1),
                r.atLeast("cooldown-minutes", 10, 0),
                r.atLeast("display-duration-seconds", 5, 1),
                r.enumValue("display-type", DisplayType.class, DisplayType.ACTIONBAR),
                // Not r.string: the engine deserialises this as MiniMessage on a region thread once
                // per reminder, so a template MiniMessage refuses -- a legacy formatting code is the
                // one an operator is likely to write -- has to be caught here rather than there. See
                // ConfigReader#miniMessage for what actually throws, and for why this warns and
                // falls back instead of refusing the boot the way an unenforceable gate does.
                r.miniMessage("message", DEFAULT_IDLE_MESSAGE));
    }

    private static ProgressCard parseProgressCard(ConfigReader r) {
        r.expect("simple-card");
        return new ProgressCard(r.enumValue("simple-card", SimpleCard.class, SimpleCard.AUTO));
    }

    private static JourneyBook parseJourneyBook(ConfigReader r) {
        r.expect("give-on-first-join", "title", "author");
        return new JourneyBook(
                r.bool("give-on-first-join", true),
                // Not r.string: the default is MiniMessage and an operator edits it as such, so
                // the template is checked here rather than by whatever first renders the book.
                r.miniMessage("title", "<gold>Ninja6 Survival Guide"),
                r.string("author", "Ninja6-MC"));
    }

    private static BossScaling parseBossScaling(ConfigReader r) {
        r.expect("enabled", "scale-resummoned-dragons", "battle-prep-seconds", "multi-dragon",
                "exit-portal-egg", "skull-drop-chance", "exit-portal-lock-during-battle",
                "exit-portal-lock-release-minutes", "respawn-on-entry");

        ConfigReader respawn = r.child("respawn-on-entry");
        respawn.expect("enabled", "participant-cooldown-hours");
        RespawnOnEntry respawnOnEntry = new RespawnOnEntry(respawn.bool("enabled", false),
                respawn.nonNegativeDecimal("participant-cooldown-hours", 6.0D));

        ConfigReader multi = r.child("multi-dragon");
        multi.expect("enabled", "multiplier", "rounding-mode", "max-dragons", "balanced-xp",
                "reset-towers-on-scale");
        MultiDragon multiDragon = new MultiDragon(
                multi.bool("enabled", true),
                multi.positiveDecimal("multiplier", 0.5D),
                multi.enumValue("rounding-mode", RoundingMode.class, RoundingMode.HALF_UP),
                multi.atLeast("max-dragons", 5, 1),
                multi.bool("balanced-xp", true),
                multi.bool("reset-towers-on-scale", false));

        ConfigReader egg = r.child("exit-portal-egg");
        egg.expect("enabled", "placement-mode");
        ExitPortalEgg exitPortalEgg = new ExitPortalEgg(
                egg.bool("enabled", true),
                egg.enumValue("placement-mode", PlacementMode.class, PlacementMode.TOP_PILLAR));

        return new BossScaling(
                r.bool("enabled", false),
                r.bool("scale-resummoned-dragons", true),
                r.atLeast("battle-prep-seconds", 30, 0),
                multiDragon,
                exitPortalEgg,
                r.decimal("skull-drop-chance", 0.05D),
                r.bool("exit-portal-lock-during-battle", true),
                r.atLeast("exit-portal-lock-release-minutes", 10, 0),
                respawnOnEntry);
    }

    private static AntiCheese parseAntiCheese(ConfigReader r) {
        r.expect("enabled", "block-bed-anchor-boss-damage", "cap-single-hit-boss-damage",
                "max-single-hit-boss-damage",
                "block-early-eye-throwing", "early-eye-rejection-message",
                "block-exit-portal-crystal-place", "block-gateway-pre-dragon",
                "outer-end-requires-dragon-fight", "outer-end-radius", "outer-end-poll-seconds");
        return new AntiCheese(
                r.bool("enabled", true),
                r.bool("block-bed-anchor-boss-damage", false),
                r.bool("cap-single-hit-boss-damage", false),
                r.decimal("max-single-hit-boss-damage", 12.0D),
                r.bool("block-early-eye-throwing", true),
                // Not r.string, for the same reason as a dimension gate's rejection-message:
                // EyeThrowListener deserialises it on a region thread on every refused throw.
                r.miniMessage("early-eye-rejection-message", DEFAULT_EARLY_EYE_REJECTION),
                r.bool("block-exit-portal-crystal-place", false),
                r.bool("block-gateway-pre-dragon", false),
                // On when absent: a file written before #278 gains the personal gate on upgrade.
                r.bool("outer-end-requires-dragon-fight", true),
                r.atLeast("outer-end-radius", 500, 1),
                r.atLeast("outer-end-poll-seconds", 2, 1));
    }

    /** Settings for the optional effect gate; independent of material tiers. */
    public record PotionProgression(boolean enabled, List<String> gatedEffects) {
        public PotionProgression {
            gatedEffects = List.copyOf(gatedEffects);
        }
    }

    private static PotionProgression parsePotionProgression(ConfigReader r) {
        r.expect("enabled", "gated-effects");
        List<String> effects = new ArrayList<>();
        for (String value : r.strings("gated-effects", List.of("fire_resistance", "strength",
                "speed", "invisibility", "turtle_master", "regeneration", "slow_falling"))) {
            String effect = BrewingEffects.canonical(value);
            if (effect != null) {
                effects.add(effect);
            } else {
                r.note("Ignoring unknown, healing or harmful gated-effects entry: " + value);
            }
        }
        return new PotionProgression(r.bool("enabled", false), effects);
    }

    private static VillagerProgression parseVillagerProgression(ConfigReader r)
            throws ConfigLoadException {
        r.expect("gate-mending-trade", "required-advancement", "hint");
        // gate-mending-trade defaults to false, so this is the section most likely to carry a key
        // nothing reads. It must not be able to refuse a boot while the gate is off. With the gate
        // on it is the other half of #92's second waiver path: a blank key beside it is a gate that
        // reports itself armed and requires nothing, and is refused at the read site.
        boolean gated = r.bool("gate-mending-trade", false);
        String advancement = r.advancementKey("required-advancement", DEFAULT_MENDING_ADVANCEMENT,
                gated);
        // Interpolated into the Mending refusal with its tags escaped, which does not neutralise a
        // legacy formatting code, so a throw at send time would cost the refused player the
        // message; see ConfigReader#miniMessage.
        String hint = r.miniMessage("hint", DEFAULT_MENDING_HINT);
        warnOnStaleMendingHint(r, gated, advancement);
        return new VillagerProgression(gated, advancement, hint);
    }

    /**
     * Warns when {@code hint} still describes the shipped advancement while
     * {@code required-advancement} no longer names it.
     *
     * <p>{@code hint} is free text and nothing can check that it describes the key beside it, so
     * only the one combination that cannot be deliberate is reported: the requirement was changed
     * and the shipped sentence left behind, which tells every refused player to go and earn
     * something the gate does not ask for. The opposite pair — a reworded hint beside the shipped
     * key — is how an operator phrases the same requirement in their own words, and warning about it
     * would fire on every server that touched the line.
     *
     * <p>A switched-off gate refuses nothing, so the sentence it would show can never render and
     * there is nothing to warn about. A blank or unresolvable key is not drift either. It already
     * carries a warning or a refusal of its own, and adding this one on top would bury it.
     *
     * <p>The check is on what the operator wrote, not on the hint that was resolved from it. A
     * reworded hint that fails to parse, or is not a string, resolves to the shipped sentence too,
     * but the operator did reword it, and that fallback is already reported under its own key.
     */
    private static void warnOnStaleMendingHint(ConfigReader r, boolean gated, String advancement) {
        // isEmpty() cannot be true here today: with the gate on, advancementKey refuses a blank or
        // unresolvable key before this is reached, and with it off the first test has returned.
        // It stays so that loosening that refusal -- to a warning and a dropped key, as the
        // switched-off path already does -- cannot turn an empty key into "the requirement
        // changed" and report a stale hint on top of the warning that matters.
        if (!gated || advancement.isEmpty() || advancement.equals(DEFAULT_MENDING_ADVANCEMENT)) {
            return;
        }
        if (!r.leftAtDefault("hint", DEFAULT_MENDING_HINT)) {
            return;
        }
        r.note("hint still reads \"" + DEFAULT_MENDING_HINT + "\" while required-advancement is now "
                + "\"" + advancement + "\", so the refusal describes a requirement this gate no "
                + "longer applies. Reword hint to match, or clear it to show the raw advancement key "
                + "instead.");
    }

    // ---------------------------------------------------------------------------------------
    // Nested model
    // ---------------------------------------------------------------------------------------

    /** Tuning profile. {@code CUSTOM} means the operator has hand-edited away from a preset. */
    public enum Profile { CORE, CASUAL, SMP_STANDARD, HARDCORE, CUSTOM }

    /** How an idle reminder reaches the player. Default {@code ACTIONBAR}. */
    public enum DisplayType { ACTIONBAR, TITLE, CHAT }

    /** Which players {@code item-progression.require-personal-credit} applies to. */
    public enum CreditScope {

        /** Every player. */
        ALL,

        /** Only holders of {@code antispeedrun.credit.required}; everyone else reads vanilla advancements. */
        PERMISSION
    }

    /**
     * When {@code /progress} draws its card in the glyph-safe shape. Default {@link #AUTO}.
     *
     * <p>Three states rather than a boolean because the interesting answer is per player, not per
     * server: audit finding R-21 records that the full card's arrows and status marks are outside
     * Bedrock's font, and a server running Geyser has both kinds of client connected at once.
     * {@code AUTO} therefore asks who is looking; the other two are the escape hatches for an
     * operator whose answer differs from the plugin's.
     */
    public enum SimpleCard {

        /** Simple for a Bedrock client, full for a Java one. */
        AUTO,

        /** Simple for everyone — a resource pack, or a client the detection does not recognise. */
        ALWAYS,

        /** Full for everyone, Bedrock included. */
        NEVER
    }

    /** How fractional dragon-scaling results are rounded. Default {@code HALF_UP}. */
    public enum RoundingMode { HALF_UP, CEIL, FLOOR }

    /** Where the bonus dragon egg is placed after a resummon. Default {@code TOP_PILLAR}. */
    public enum PlacementMode { TOP_PILLAR, ITEM_DROP, NONE }

    /**
     * Section 1. Both gates are always present; an absent block in the file means the gate runs on
     * its shipped defaults, not that it is disabled.
     */
    public record DimensionGates(DimensionGate nether, DimensionGate theEnd, boolean gatePluginTeleports) {
        public DimensionGates(DimensionGate nether, DimensionGate theEnd) {
            this(nether, theEnd, true);
        }

        public DimensionGates {
            Objects.requireNonNull(nether, "nether");
            Objects.requireNonNull(theEnd, "theEnd");
        }
    }

    /**
     * One dimension gate.
     *
     * @param enabled               default {@code true}
     * @param requirePlaytimeHours  hours of {@code PLAY_ONE_MINUTE} required; default {@code 0.0},
     *                              meaning the gate is advancement-driven
     * @param requireAccountAgeDays days since first join required; default {@code 0}. See #33 R-15:
     *                              {@code getFirstPlayed()} measures first join to <em>this</em>
     *                              server, so a non-zero value seals the dimension for everyone on
     *                              a fresh world
     * @param requireAdvancements   namespaced advancement keys, all of which must be earned;
     *                              defaults per dimension as shipped. Canonical: trimmed, with the
     *                              implicit {@code minecraft:} namespace supplied, and already
     *                              proven resolvable by {@link AdvancementKeys}
     * @param rejectionMessage      MiniMessage shown on a blocked entry attempt
     */
    public record DimensionGate(
            boolean enabled,
            double requirePlaytimeHours,
            int requireAccountAgeDays,
            List<String> requireAdvancements,
            String rejectionMessage) {
        public DimensionGate {
            requireAdvancements = List.copyOf(requireAdvancements);
            Objects.requireNonNull(rejectionMessage, "rejectionMessage");
        }
    }

    /**
     * Section 2.
     *
     * @param enabled                 default {@code true}
     * @param dropRecallEnabled       a player may always re-collect an item entity they dropped or
     *                                died with; default {@code true}
     * @param gateDispensers          default {@code true}
     * @param gateNestedBundles       default {@code true}
     * @param feedbackCooldownSeconds throttle between action-bar warnings; default {@code 3}
     * @param rejectionMessage        MiniMessage with {@code {ITEM}} and {@code {REQUIREMENT}}
     * @param gatedItems              tiers in document order. A {@code List}, not a map: order is
     *                                the tie-break input Task 4.2.1 needs for its
     *                                most-restrictive-wins precedence rule, and no
     *                                {@code java.util.HashMap} holds cross-thread state
     * @param requirePersonalCredit   the six possession-triggered gate advancements are answered
     *                                from the player's own recorded actions instead of the vanilla
     *                                advancement (#210). Every gate that requires one reads it,
     *                                dimension gates included, whatever {@code enabled} says;
     *                                default {@code true}
     * @param countStructureLoot      loot the player generated may stand in for finding iron or a
     *                                diamond, never for smelting or crafting; default {@code true}
     * @param personalCreditScope     which players {@code requirePersonalCredit} applies to;
     *                                default {@link CreditScope#ALL}
     * @param requireElytraCollection require personal collection from an original natural End Ship
     *                                frame, independently of other credits; default {@code false}
     * @param requireShulkerCollection require a personal Shulker kill that drops a shell; default false
     * @param gateShulkerBoxes        also require that credit for every Shulker Box; default false
     */
    public record ItemProgression(
            boolean enabled,
            boolean dropRecallEnabled,
            boolean gateDispensers,
            boolean gateNestedBundles,
            int feedbackCooldownSeconds,
            String rejectionMessage,
            List<ItemTier> gatedItems,
            boolean requirePersonalCredit,
            boolean countStructureLoot,
            CreditScope personalCreditScope,
            boolean requireElytraCollection,
            boolean requireShulkerCollection,
            boolean gateShulkerBoxes) {
        public ItemProgression {
            Objects.requireNonNull(rejectionMessage, "rejectionMessage");
            Objects.requireNonNull(personalCreditScope, "personalCreditScope");
            gatedItems = List.copyOf(gatedItems);
        }

        /** Whether personal actions replace vanilla advancements for this player. */
        public boolean personalCreditApplies(boolean hasRequiredPermission) {
            return requirePersonalCredit
                    && (personalCreditScope == CreditScope.ALL || hasRequiredPermission);
        }

        /** A presentation snapshot whose credit wording matches this player's requirements. */
        public ItemProgression forViewer(boolean hasRequiredPermission) {
            return new ItemProgression(enabled, dropRecallEnabled, gateDispensers, gateNestedBundles,
                    feedbackCooldownSeconds, rejectionMessage, gatedItems,
                    personalCreditApplies(hasRequiredPermission), countStructureLoot, personalCreditScope,
                    elytraCollectionApplies(hasRequiredPermission),
                    shulkerCollectionApplies(hasRequiredPermission), gateShulkerBoxes);
        }

        /** Whether personally collecting an Elytra is required for this player. */
        public boolean elytraCollectionApplies(boolean hasRequiredPermission) {
            return requireElytraCollection
                    && (personalCreditScope == CreditScope.ALL || hasRequiredPermission);
        }

        /** Whether the optional Shulker credit applies to this player. */
        public boolean shulkerCollectionApplies(boolean hasRequiredPermission) {
            return requireShulkerCollection
                    && (personalCreditScope == CreditScope.ALL || hasRequiredPermission);
        }

        /** Compatibility with callers that only configured the Elytra option. */
        public ItemProgression(boolean enabled, boolean dropRecallEnabled, boolean gateDispensers,
                               boolean gateNestedBundles, int feedbackCooldownSeconds,
                               String rejectionMessage, List<ItemTier> gatedItems,
                               boolean requirePersonalCredit, boolean countStructureLoot,
                               CreditScope personalCreditScope, boolean requireElytraCollection) {
            this(enabled, dropRecallEnabled, gateDispensers, gateNestedBundles, feedbackCooldownSeconds,
                    rejectionMessage, gatedItems, requirePersonalCredit, countStructureLoot,
                    personalCreditScope, requireElytraCollection, false, false);
        }

        /** Existing callers keep the optional collection requirement switched off. */
        public ItemProgression(boolean enabled, boolean dropRecallEnabled, boolean gateDispensers,
                               boolean gateNestedBundles, int feedbackCooldownSeconds,
                               String rejectionMessage, List<ItemTier> gatedItems,
                               boolean requirePersonalCredit, boolean countStructureLoot,
                               CreditScope personalCreditScope) {
            this(enabled, dropRecallEnabled, gateDispensers, gateNestedBundles, feedbackCooldownSeconds,
                    rejectionMessage, gatedItems, requirePersonalCredit, countStructureLoot,
                    personalCreditScope, false);
        }

        /** With {@link CreditScope#ALL}, the scope every server had before the setting existed. */
        public ItemProgression(boolean enabled, boolean dropRecallEnabled, boolean gateDispensers,
                               boolean gateNestedBundles, int feedbackCooldownSeconds,
                               String rejectionMessage, List<ItemTier> gatedItems,
                               boolean requirePersonalCredit, boolean countStructureLoot) {
            this(enabled, dropRecallEnabled, gateDispensers, gateNestedBundles, feedbackCooldownSeconds,
                    rejectionMessage, gatedItems, requirePersonalCredit, countStructureLoot,
                    CreditScope.ALL);
        }

        /** The tier with this configuration id, if declared. */
        public Optional<ItemTier> tier(String id) {
            for (ItemTier tier : gatedItems) {
                if (tier.id().equals(id)) {
                    return Optional.of(tier);
                }
            }
            return Optional.empty();
        }
    }

    /**
     * One gated item tier, exactly as configured. Patterns are raw: {@code PREFIX} ({@code IRON_*}),
     * {@code SUFFIX} ({@code *_IRON_ORE}) and {@code CONTAINS} ({@code *_IRON_*}) forms all appear
     * in the shipped file, and compiling them into material sets belongs to Task 4.2.1 (#11).
     *
     * @param id                    the configuration key, for example {@code iron-tier}
     * @param matchPatterns         wildcard material patterns; default empty
     * @param excludeMaterials      material names removed after pattern matching; default empty
     * @param items                 explicitly named materials; default empty
     * @param requireAdvancements   advancement keys required to hold the tier, canonical and proven
     *                              resolvable by {@link AdvancementKeys}; default empty
     * @param requirePlaytimeHours  default {@code 0.0}
     * @param requireAccountAgeDays default {@code 0}
     * @param hint                  player-facing text explaining how to unlock; default empty
     */
    public record ItemTier(
            String id,
            List<String> matchPatterns,
            List<String> excludeMaterials,
            List<String> items,
            List<String> requireAdvancements,
            List<PersonalCredit> requireCredits,
            double requirePlaytimeHours,
            int requireAccountAgeDays,
            String hint) {
        public ItemTier(String id, List<String> matchPatterns, List<String> excludeMaterials,
                        List<String> items, List<String> requireAdvancements,
                        double requirePlaytimeHours, int requireAccountAgeDays, String hint) {
            this(id, matchPatterns, excludeMaterials, items, requireAdvancements, List.of(),
                    requirePlaytimeHours, requireAccountAgeDays, hint);
        }

        public ItemTier {
            Objects.requireNonNull(id, "id");
            matchPatterns = List.copyOf(matchPatterns);
            excludeMaterials = List.copyOf(excludeMaterials);
            items = List.copyOf(items);
            requireCredits = List.copyOf(requireCredits);
            requireAdvancements = List.copyOf(requireAdvancements);
            Objects.requireNonNull(hint, "hint");
        }
    }

    /**
     * Section 3.
     *
     * @param enabled                          default {@code true}
     * @param gateNaturalTrimChests            default {@code false}, so dungeon-chest templates stay lootable
     * @param blockUnearnedTemplateDuplication default {@code true}
     * @param blockUnearnedSmithing            default {@code true}
     * @param blockWearingUnearnedTrims        default {@code true}
     */
    public record TrimProgression(
            boolean enabled,
            boolean gateNaturalTrimChests,
            boolean blockUnearnedTemplateDuplication,
            boolean blockUnearnedSmithing,
            boolean blockWearingUnearnedTrims) {
    }

    /**
     * Section 4.
     *
     * @param enabled                default {@code true}
     * @param standStillSeconds      default {@code 15}
     * @param cooldownMinutes        default {@code 10}
     * @param displayDurationSeconds default {@code 5}
     * @param displayType            default {@link DisplayType#ACTIONBAR}
     * @param message                MiniMessage with {@code {NEXT_STEP}}
     */
    public record IdleReminder(
            boolean enabled,
            int standStillSeconds,
            int cooldownMinutes,
            int displayDurationSeconds,
            DisplayType displayType,
            String message) {
        public IdleReminder {
            Objects.requireNonNull(displayType, "displayType");
            Objects.requireNonNull(message, "message");
        }
    }

    /**
     * Section 4a.
     *
     * @param simpleCard default {@link SimpleCard#AUTO}
     */
    public record ProgressCard(SimpleCard simpleCard) {
        public ProgressCard {
            Objects.requireNonNull(simpleCard, "simpleCard");
        }
    }

    /**
     * Section 5.
     *
     * @param giveOnFirstJoin default {@code true}
     * @param title           default {@code "<gold>Ninja6 Survival Guide"}
     * @param author          default {@code "Ninja6-MC"}
     */
    public record JourneyBook(boolean giveOnFirstJoin, String title, String author) {
        public JourneyBook {
            Objects.requireNonNull(title, "title");
            Objects.requireNonNull(author, "author");
        }
    }

    /**
     * Section 6.
     *
     * @param enabled                      default {@code false}
     * @param scaleResummonedDragons       default {@code true}
     * @param battlePrepSeconds            reinforcement window on End entry or resummon; default {@code 30}
     * @param multiDragon                  multi-dragon scaling sub-section
     * @param exitPortalEgg                exit-portal egg sub-section
     * @param skullDropChance              default {@code 0.05}
     * @param exitPortalLockDuringBattle   default {@code true}; a no-op during a world's first
     *                                     fight, when the exit portal does not exist yet
     * @param exitPortalLockReleaseMinutes escape valve after no dragon damage; default {@code 10},
     *                                     {@code 0} disables the release
     * @param respawnOnEntry               respawn-on-entry sub-section (#271)
     */
    public record BossScaling(
            boolean enabled,
            boolean scaleResummonedDragons,
            int battlePrepSeconds,
            MultiDragon multiDragon,
            ExitPortalEgg exitPortalEgg,
            double skullDropChance,
            boolean exitPortalLockDuringBattle,
            int exitPortalLockReleaseMinutes,
            RespawnOnEntry respawnOnEntry) {
        public BossScaling {
            Objects.requireNonNull(multiDragon, "multiDragon");
            Objects.requireNonNull(exitPortalEgg, "exitPortalEgg");
            Objects.requireNonNull(respawnOnEntry, "respawnOnEntry");
        }
    }

    /**
     * {@code boss-scaling.respawn-on-entry} (#271): start vanilla's dragon respawn when a player
     * enters an End whose dragon is dead.
     *
     * @param enabled                  default {@code false}
     * @param participantCooldownHours how long after a won fight its participants cannot start a
     *                                 respawn by entering (#272); default {@code 6.0}, {@code 0}
     *                                 for no cooldown
     */
    public record RespawnOnEntry(boolean enabled, double participantCooldownHours) {
    }

    /**
     * @param enabled      default {@code true}
     * @param multiplier   scaling factor, must be greater than {@code 0.0}; default {@code 0.5}
     * @param roundingMode default {@link RoundingMode#HALF_UP}
     * @param maxDragons   default {@code 5}
     * @param balancedXp   first dragon full XP, secondary dragons 1,000 XP; default {@code true}
     * @param resetTowersOnScale rebuild every pillar's End crystal and cage when a window spawns
     *                     extra dragons; default {@code false}
     */
    public record MultiDragon(
            boolean enabled,
            double multiplier,
            RoundingMode roundingMode,
            int maxDragons,
            boolean balancedXp,
            boolean resetTowersOnScale) {
        public MultiDragon {
            Objects.requireNonNull(roundingMode, "roundingMode");
        }
    }

    /**
     * @param enabled       default {@code true}
     * @param placementMode default {@link PlacementMode#TOP_PILLAR}
     */
    public record ExitPortalEgg(boolean enabled, PlacementMode placementMode) {
        public ExitPortalEgg {
            Objects.requireNonNull(placementMode, "placementMode");
        }
    }

    /**
     * Section 7.
     *
     * @param enabled                     default {@code true}
     * @param blockBedAnchorBossDamage    cancels {@code BAD_RESPAWN_POINT} (bed and respawn anchor) damage against bosses (#39); default {@code false}
     * @param capSingleHitBossDamage      whether {@code maxSingleHitBossDamage} is enforced (#24);
     *                                    default {@code false}, so the cap ships off
     * @param maxSingleHitBossDamage      time-to-kill budget, not just an anti-one-shot guard;
     *                                    default {@code 12.0}
     * @param blockEarlyEyeThrowing       refuses an Eye of Ender throw until the player has found a
     *                                    Nether Fortress (#7); default {@code true}
     * @param earlyEyeRejectionMessage    MiniMessage sent to the action bar when a throw is refused;
     *                                    validated at load like every rejection message
     * @param blockExitPortalCrystalPlace refuses an End Crystal placed on the exit portal's centre column (#25); default {@code false}
     * @param blockGatewayPreDragon       holds everyone inside {@code outerEndRadius} until the
     *                                    world's first dragon dies (#26); default {@code false}
     * @param outerEndRequiresDragonFight holds each player inside {@code outerEndRadius} until they
     *                                    have the {@code dragon-fight} credit (#278); default {@code true}
     * @param outerEndRadius              the dragon area both boundary rules hold players inside; default {@code 500}
     * @param outerEndPollSeconds         bounds poll interval; default {@code 2}
     */
    public record AntiCheese(
            boolean enabled,
            boolean blockBedAnchorBossDamage,
            boolean capSingleHitBossDamage,
            double maxSingleHitBossDamage,
            boolean blockEarlyEyeThrowing,
            String earlyEyeRejectionMessage,
            boolean blockExitPortalCrystalPlace,
            boolean blockGatewayPreDragon,
            boolean outerEndRequiresDragonFight,
            int outerEndRadius,
            int outerEndPollSeconds) {
        public AntiCheese {
            Objects.requireNonNull(earlyEyeRejectionMessage, "earlyEyeRejectionMessage");
        }
    }

    /**
     * Section 8.
     *
     * @param gateMendingTrade    default {@code false}
     * @param requiredAdvancement canonical advancement key, or {@code ""} when the operator has
     *                            cleared it to mean "gate the trade, require no advancement";
     *                            default {@code "minecraft:story/cure_zombie_villager"}
     * @param hint                player-facing text for {@code {REQUIREMENT}} when the Mending
     *                            trade is refused; default {@code "Cure a Zombie Villager (Zombie
     *                            Doctor)"}, describing the default advancement. Blank falls back to
     *                            naming the outstanding advancement key, as an item tier's blank
     *                            hint does
     */
    public record VillagerProgression(boolean gateMendingTrade, String requiredAdvancement,
                                      String hint) {
        public VillagerProgression {
            Objects.requireNonNull(requiredAdvancement, "requiredAdvancement");
            Objects.requireNonNull(hint, "hint");
        }
    }
}
