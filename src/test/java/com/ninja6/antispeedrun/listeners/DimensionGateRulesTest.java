package com.ninja6.antispeedrun.listeners;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.error.YAMLException;

import com.ninja6.antispeedrun.config.ConfigLoadException;
import com.ninja6.antispeedrun.config.ConfigSection;
import com.ninja6.antispeedrun.config.MapConfigSection;
import com.ninja6.antispeedrun.config.PluginConfig;
import com.ninja6.antispeedrun.progression.EligibilityResult;
import com.ninja6.antispeedrun.progression.MilestoneEvaluator;
import com.ninja6.antispeedrun.progression.MilestoneRequirement;
import com.ninja6.antispeedrun.progression.PlayerProgressionSnapshot;
import com.ninja6.antispeedrun.storage.DimensionUnlock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The dimension gate's decision, exercised without a server.
 *
 * <p>Everything here runs against a real {@link PluginConfig} parsed from real YAML — including the
 * {@code config.yml} the plugin actually ships — so the gate is tested against the configuration
 * operators will have, not against a fixture invented for the test.
 *
 * <h2>Why there is not a single hour or day literal below — finding R-02</h2>
 *
 * #34's acceptance criteria quote "playtime &lt; 2h" and "&lt; 20h, age &lt; 7d". The shipped file
 * sets both to {@code 0}. A test asserting the criteria as written would fail on the configuration
 * that ships, so these assert the <em>mechanism</em>: that the gate reads
 * {@code dimension-gates.*.require-*}, and that with every threshold at zero the gate is decided by
 * advancements alone. {@link ShippedConfiguration} pins that the shipped file really is all-zeroes,
 * so this stays honest if the defaults ever move.
 */
class DimensionGateRulesTest {

    // -------------------------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------------------------

    private static ConfigSection parse(Reader reader, String name) throws ConfigLoadException {
        Object root;
        try {
            root = new Yaml().load(reader);
        } catch (YAMLException failure) {
            throw new ConfigLoadException(name + " could not be parsed: " + failure.getMessage(), failure);
        }
        if (root == null) {
            return MapConfigSection.EMPTY;
        }
        if (!(root instanceof Map<?, ?> mapping)) {
            throw new ConfigLoadException(name + " root is not a mapping");
        }
        return MapConfigSection.of(mapping);
    }

    private static PluginConfig yaml(String document) throws ConfigLoadException {
        return PluginConfig.from(parse(new StringReader(document), "<inline document>"));
    }

    /** The config.yml this plugin actually ships. */
    private static PluginConfig shipped() throws ConfigLoadException, IOException {
        try (InputStream in = DimensionGateRulesTest.class.getResourceAsStream("/config.yml")) {
            assertNotNull(in, "src/main/resources/config.yml must be on the test classpath");
            try (Reader reader = new InputStreamReader(in, StandardCharsets.UTF_8)) {
                return PluginConfig.from(parse(reader, "config.yml"));
            }
        }
    }

    /**
     * A player's captured facts: which of the queried advancements they hold, with a playtime and
     * a tenure far beyond anything {@code config.yml} can ask for — so that whatever these tests
     * observe is attributable to the advancements alone.
     */
    private static PlayerProgressionSnapshot holding(List<String> earned, List<String> queried) {
        return new PlayerProgressionSnapshot(
                Set.copyOf(queried), Set.copyOf(earned), Set.of(), 1_000.0D, 3_650L, true, 0L);
    }

    // -------------------------------------------------------------------------------------------

    @Nested
    @DisplayName("which gate a transit engages")
    class GatedDestination {

        @Test
        @DisplayName("arriving in the Nether engages the Nether gate")
        void netherArrival() throws Exception {
            assertEquals(Optional.of(DimensionUnlock.NETHER),
                    DimensionGateRules.gatedDestination(
                            EnvironmentKind.OVERWORLD, EnvironmentKind.NETHER, shipped()));
        }

        @Test
        @DisplayName("arriving in the End engages the End gate, from either side")
        void endArrival() throws Exception {
            PluginConfig config = shipped();
            assertEquals(Optional.of(DimensionUnlock.THE_END),
                    DimensionGateRules.gatedDestination(
                            EnvironmentKind.OVERWORLD, EnvironmentKind.THE_END, config));
            assertEquals(Optional.of(DimensionUnlock.THE_END),
                    DimensionGateRules.gatedDestination(
                            EnvironmentKind.NETHER, EnvironmentKind.THE_END, config));
        }

        /**
         * #6's second acceptance criterion, and the one whose failure would be felt by every other
         * plugin on the server rather than by this one. Asserted for every kind, explicitly, rather
         * than left to follow from the Overworld case.
         */
        @Test
        @DisplayName("an intra-dimensional teleport engages nothing, in every dimension")
        void intraDimensionalIsUntouched() throws Exception {
            PluginConfig config = shipped();
            for (EnvironmentKind kind : EnvironmentKind.values()) {
                assertEquals(Optional.empty(),
                        DimensionGateRules.gatedDestination(kind, kind, config),
                        kind + " -> " + kind + " is /spawn or an RTP, not a dimension change");
            }
        }

        @Test
        @DisplayName("leaving a gated dimension is never gated")
        void leavingIsUngated() throws Exception {
            PluginConfig config = shipped();
            assertEquals(Optional.empty(), DimensionGateRules.gatedDestination(
                    EnvironmentKind.NETHER, EnvironmentKind.OVERWORLD, config));
            assertEquals(Optional.empty(), DimensionGateRules.gatedDestination(
                    EnvironmentKind.THE_END, EnvironmentKind.OVERWORLD, config));
        }

        @Test
        @DisplayName("a custom dimension is not one of the two gates")
        void customIsUngated() throws Exception {
            assertEquals(Optional.empty(), DimensionGateRules.gatedDestination(
                    EnvironmentKind.OVERWORLD, EnvironmentKind.CUSTOM, shipped()));
        }

        @Test
        @DisplayName("a disabled gate engages nothing")
        void disabledGate() throws Exception {
            PluginConfig config = yaml("""
                    dimension-gates:
                      nether:
                        enabled: false
                      the_end:
                        enabled: true
                    """);
            assertEquals(Optional.empty(), DimensionGateRules.gatedDestination(
                    EnvironmentKind.OVERWORLD, EnvironmentKind.NETHER, config));
            assertEquals(Optional.of(DimensionUnlock.THE_END), DimensionGateRules.gatedDestination(
                    EnvironmentKind.OVERWORLD, EnvironmentKind.THE_END, config));
        }
    }

    @Nested
    @DisplayName("the shipped configuration - finding R-02")
    class ShippedConfiguration {

        /**
         * The assertion #34's amended criteria actually ask for: the file that ships gates on
         * advancements and nothing else. If someone sets a non-zero default here, this fails and
         * the criteria have to be revisited rather than quietly diverging again.
         */
        @Test
        @DisplayName("every require-* threshold is zero, so both gates are advancement-driven")
        void thresholdsAreAllZero() throws Exception {
            PluginConfig config = shipped();
            for (DimensionUnlock dimension : DimensionUnlock.values()) {
                MilestoneRequirement requirement = DimensionGateRules.requirement(dimension, config);
                assertEquals(0.0D, requirement.playtimeHours(),
                        dimension + " ships with require-playtime-hours at 0");
                assertEquals(0, requirement.accountAgeDays(),
                        dimension + " ships with require-account-age-days at 0");
                assertFalse(requirement.advancements().isEmpty(),
                        dimension + " must therefore be decided by advancements alone");
            }
        }

        @Test
        @DisplayName("the requirement is read from the config keys, not from a literal")
        void requirementTracksTheConfiguredKeys() throws Exception {
            PluginConfig config = yaml("""
                    dimension-gates:
                      nether:
                        require-playtime-hours: 2.5
                        require-account-age-days: 7
                        require-advancements:
                          - "story/smelt_iron"
                    """);
            MilestoneRequirement requirement =
                    DimensionGateRules.requirement(DimensionUnlock.NETHER, config);
            assertEquals(2.5D, requirement.playtimeHours());
            assertEquals(7, requirement.accountAgeDays());
            assertEquals(List.of("minecraft:story/smelt_iron"), requirement.advancements());
        }

        /**
         * The gate on the shipped, all-zeroes configuration: earning the advancement is the whole
         * of it, and a player who has not is blocked regardless of how long they have played.
         */
        @Test
        @DisplayName("on the shipped config the Nether gate turns on the advancement alone")
        void advancementDrivesTheShippedNetherGate() throws Exception {
            MilestoneRequirement nether =
                    DimensionGateRules.requirement(DimensionUnlock.NETHER, shipped());
            List<String> queried = nether.advancements();

            EligibilityResult without =
                    MilestoneEvaluator.evaluate(nether, holding(List.of(), queried));
            assertFalse(without.eligible(), "a fresh player is refused the Nether");
            assertEquals(queried, without.missingAdvancements());

            EligibilityResult with = MilestoneEvaluator.evaluate(nether, holding(queried, queried));
            assertTrue(with.eligible(), "smelting iron is the whole of the shipped Nether gate");
        }

        @Test
        @DisplayName("on the shipped config the End gate needs every configured advancement")
        void everyEndAdvancementIsRequired() throws Exception {
            MilestoneRequirement end =
                    DimensionGateRules.requirement(DimensionUnlock.THE_END, shipped());
            List<String> queried = end.advancements();
            assertTrue(queried.size() > 1, "the shipped End gate lists several advancements");

            for (int i = 0; i < queried.size(); i++) {
                List<String> allButOne = new java.util.ArrayList<>(queried);
                String withheld = allButOne.remove(i);
                assertFalse(MilestoneEvaluator.evaluate(end, holding(allButOne, queried)).eligible(),
                        "the End must stay sealed while " + withheld + " is outstanding");
            }
            assertTrue(MilestoneEvaluator.evaluate(end, holding(queried, queried)).eligible());
        }
    }

    @Nested
    @DisplayName("waivers")
    class Waivers {

        @Test
        @DisplayName("no waiver at all leaves the gate in force")
        void noneWaives() {
            assertFalse(DimensionGateRules.waived(false, false, false));
        }

        @Test
        @DisplayName("each of the three waivers is sufficient on its own")
        void anyOneWaives() {
            assertTrue(DimensionGateRules.waived(true, false, false), "the bypass permission");
            assertTrue(DimensionGateRules.waived(false, true, false), "a timed /asr bypass grant");
            assertTrue(DimensionGateRules.waived(false, false, true), "an /asr unlock override");
        }
    }

    @Nested
    @DisplayName("the arrival backstop -- #100")
    class ArrivalBackstop {

        @Test
        @DisplayName("ineligible, unwaived and undecided is the bypass, and the only rejection")
        void nothingCoversTheArrival() {
            assertEquals(DimensionGateRules.Arrival.REJECTED,
                    DimensionGateRules.arrival(false, false, false));
        }

        @Test
        @DisplayName("each of the three covers of a legitimate arrival is sufficient on its own")
        void anyOneAllows() {
            assertEquals(DimensionGateRules.Arrival.ALLOWED,
                    DimensionGateRules.arrival(true, false, false),
                    "an exemption an upstream handler already recorded");
            assertEquals(DimensionGateRules.Arrival.ALLOWED,
                    DimensionGateRules.arrival(false, true, false),
                    "a waiver: the permission, a bypass grant or an unlock");
            assertEquals(DimensionGateRules.Arrival.ALLOWED,
                    DimensionGateRules.arrival(false, false, true),
                    "the player meeting the requirement -- the ordinary case");
        }

        @Test
        @DisplayName("a player the gate just let through is never bounced by the backstop")
        void eligibilityAloneIsEnough() {
            // #100's second acceptance criterion, stated as its own case because it is the one a
            // future change would break: on Paper an eligible player's transit is not intercepted
            // at all, so nothing records anything, and eligible-but-undecided has to be ALLOWED.
            assertEquals(DimensionGateRules.Arrival.ALLOWED,
                    DimensionGateRules.arrival(false, false, true));
        }

        @Test
        @DisplayName("a recorded decision covers the arrival that follows it")
        void decisionHoldsWithinTheWindow() {
            long recordedAt = 1_000_000L;
            assertTrue(DimensionGateRules.decisionHolds(recordedAt, recordedAt),
                    "the same instant");
            assertTrue(DimensionGateRules.decisionHolds(recordedAt, recordedAt + 50L),
                    "a tick later, which is when the arrival actually lands");
            assertTrue(DimensionGateRules.decisionHolds(
                    recordedAt, recordedAt + DimensionGateRules.DECISION_WINDOW_MILLIS - 1L));
        }

        @Test
        @DisplayName("a decision nothing consumed expires rather than covering a later arrival")
        void decisionExpires() {
            long recordedAt = 1_000_000L;
            assertFalse(DimensionGateRules.decisionHolds(
                    recordedAt, recordedAt + DimensionGateRules.DECISION_WINDOW_MILLIS));
            assertFalse(DimensionGateRules.decisionHolds(recordedAt, recordedAt + 60_000L));
        }

        @Test
        @DisplayName("a decision timestamped in the future is a clock artefact, not a free pass")
        void decisionFromTheFutureIsStale() {
            // The two timestamps can be taken on different Folia region threads and
            // currentTimeMillis is not monotonic. Reading a negative age as "very fresh" would turn
            // a clock adjustment into an open gate; reading it as stale costs a bounce instead.
            assertFalse(DimensionGateRules.decisionHolds(1_000_000L, 999_000L));
        }

        /**
         * A world change that is not a transit, decided deliberately rather than by omission.
         *
         * <p>A respawn in a world other than the death world adds the player to it like any
         * transit, so the backstop sees it, and that path fires no {@code PlayerTeleportEvent}, so
         * it can leave no note. A player respawning at a Nether
         * anchor they set while waived therefore arrives undecided, and the gate returns them. This
         * pins that as the intended answer: the anchor is a standing re-entry into a dimension the
         * gate currently closes, and re-reading eligibility and the waiver is what lets a player who
         * still qualifies keep using it.
         */
        @Test
        @DisplayName("a respawn at an anchor in a gated dimension is judged like any other arrival")
        void crossWorldRespawnIsNotExempt() {
            assertEquals(DimensionGateRules.Arrival.REJECTED,
                    DimensionGateRules.arrival(false, false, false),
                    "no note can exist for a respawn, so an ineligible unwaived player is returned");
            assertEquals(DimensionGateRules.Arrival.ALLOWED,
                    DimensionGateRules.arrival(false, true, false),
                    "a player still waived keeps the anchor and the arrival");
            assertEquals(DimensionGateRules.Arrival.ALLOWED,
                    DimensionGateRules.arrival(false, false, true),
                    "and so does one who has since earned the gate");
        }
    }

    /**
     * Which world-adds are arrivals to judge — #127.
     *
     * <p>The backstop moved from {@code PlayerChangedWorldEvent}, which Folia never fires, to
     * {@code EntityAddToWorldEvent}, which says only which world a player is being added to. That
     * also fires on login and, on Folia, on a move between regions of one world, so whether an add
     * is a change of world at all is now decided here, from the world the player was last added to.
     */
    @Nested
    @DisplayName("telling an arrival from any other add -- #127")
    class Departure {

        private static final UUID OVERWORLD = UUID.randomUUID();
        private static final UUID NETHER_WORLD = UUID.randomUUID();

        @Test
        @DisplayName("the first add on record is a login, not an arrival")
        void firstAddIsNotAnArrival() {
            assertTrue(DimensionGateRules.departure(null, NETHER_WORLD).isEmpty(),
                    "a player who logs in standing in the Nether has come from nowhere on record");
        }

        @Test
        @DisplayName("an add to the world already on record is a move inside it")
        void sameWorldIsNotAnArrival() {
            assertTrue(DimensionGateRules.departure(NETHER_WORLD, NETHER_WORLD).isEmpty(),
                    "a teleportAsync into another region of the Nether, or a respawn there, re-adds the player to the Nether");
        }

        @Test
        @DisplayName("an add to another world names the world that was left")
        void otherWorldIsAnArrivalFromIt() {
            assertEquals(Optional.of(OVERWORLD), DimensionGateRules.departure(OVERWORLD, NETHER_WORLD),
                    "the source world is what the gate is judged from and where a return goes");
        }

        @Test
        @DisplayName("a login and a change of world each open an arrival")
        void loginAndWorldChangeOpenAnArrival() {
            assertTrue(DimensionGateRules.opensArrival(null, NETHER_WORLD));
            assertTrue(DimensionGateRules.opensArrival(OVERWORLD, NETHER_WORLD));
        }

        @Test
        @DisplayName("a move inside the world leaves a pending return standing (#315)")
        void sameWorldMoveKeepsThePendingArrival() {
            assertFalse(DimensionGateRules.opensArrival(NETHER_WORLD, NETHER_WORLD),
                    "Folia re-adds a player it moves between regions; a new arrival there would cancel the return");
        }
    }

    /**
     * The ledger behind {@code decided} — #100, and the two ways a note escaped its own transit.
     *
     * <p>{@link DimensionGateRules#arrival} being right about a {@code boolean} says nothing about
     * where that {@code boolean} came from. These are the rules that produce it: a note names the
     * world it was taken about, it is spent once, and it expires. An earlier revision keyed notes on
     * the gate alone, which made every note a bearer token — written by one transit, spendable on
     * any other, including the unreported Folia vehicle transit the backstop exists to catch.
     */
    @Nested
    @DisplayName("the decision ledger -- #100")
    class DecisionLedger {

        private static final UUID NETHER_WORLD = UUID.randomUUID();

        /** A second Nether world, as a multiverse server has. One gate, two destinations. */
        private static final UUID OTHER_NETHER_WORLD = UUID.randomUUID();

        private static final long NOW = 1_000_000L;

        private final Map<DimensionUnlock, DimensionGateRules.Decision> notes = new HashMap<>();

        @Test
        @DisplayName("a note covers the arrival it was written for")
        void coversItsOwnArrival() {
            DimensionGateRules.note(notes, DimensionUnlock.NETHER, NETHER_WORLD, NOW);
            assertTrue(DimensionGateRules.consume(notes, DimensionUnlock.NETHER, NETHER_WORLD,
                    NOW + 50L));
        }

        @Test
        @DisplayName("and no other: a note for one world is not spendable on an arrival elsewhere")
        void doesNotCoverAnotherWorld() {
            DimensionGateRules.note(notes, DimensionUnlock.NETHER, OTHER_NETHER_WORLD, NOW);
            assertFalse(DimensionGateRules.consume(notes, DimensionUnlock.NETHER, NETHER_WORLD,
                    NOW + 50L),
                    "the same gate, a different destination, and nothing decided this arrival");
        }

        @Test
        @DisplayName("nor another gate: a NETHER note does nothing for an END arrival")
        void doesNotCoverAnotherGate() {
            DimensionGateRules.note(notes, DimensionUnlock.NETHER, NETHER_WORLD, NOW);
            assertFalse(DimensionGateRules.consume(notes, DimensionUnlock.THE_END, NETHER_WORLD,
                    NOW + 50L));
        }

        @Test
        @DisplayName("a note is spent once, so one /tp does not clear a run of arrivals")
        void isSpentOnce() {
            DimensionGateRules.note(notes, DimensionUnlock.NETHER, NETHER_WORLD, NOW);
            assertTrue(DimensionGateRules.consume(notes, DimensionUnlock.NETHER, NETHER_WORLD, NOW));
            assertFalse(DimensionGateRules.consume(notes, DimensionUnlock.NETHER, NETHER_WORLD, NOW),
                    "the second arrival has nothing covering it");
        }

        /**
         * A mismatched note is removed as well as refused. Leaving it would let a player bounced at
         * one destination keep arriving until they found the one it fits.
         */
        @Test
        @DisplayName("a note that does not fit is discarded rather than left to be retried against")
        void mismatchIsStillConsumed() {
            DimensionGateRules.note(notes, DimensionUnlock.NETHER, OTHER_NETHER_WORLD, NOW);
            assertFalse(DimensionGateRules.consume(notes, DimensionUnlock.NETHER, NETHER_WORLD, NOW));
            assertFalse(DimensionGateRules.consume(notes, DimensionUnlock.NETHER,
                    OTHER_NETHER_WORLD, NOW),
                    "and is gone even for the arrival it did name");
        }

        @Test
        @DisplayName("retracting takes back a note nothing consumed, so a refused command leaves none")
        void retractRemovesAnUnconsumedNote() {
            DimensionGateRules.note(notes, DimensionUnlock.NETHER, NETHER_WORLD, NOW);
            assertTrue(DimensionGateRules.retract(notes, DimensionUnlock.NETHER, NETHER_WORLD, NOW));
            assertFalse(DimensionGateRules.consume(notes, DimensionUnlock.NETHER, NETHER_WORLD,
                    NOW + 50L));
        }

        @Test
        @DisplayName("retracting a note an arrival already consumed removes nothing")
        void retractAfterConsumeIsANoOp() {
            DimensionGateRules.note(notes, DimensionUnlock.NETHER, NETHER_WORLD, NOW);
            assertTrue(DimensionGateRules.consume(notes, DimensionUnlock.NETHER, NETHER_WORLD, NOW));
            assertFalse(DimensionGateRules.retract(notes, DimensionUnlock.NETHER, NETHER_WORLD, NOW));
        }

        @Test
        @DisplayName("retracting leaves a note written since, for another world or at another time")
        void retractKeepsALaterNote() {
            DimensionGateRules.note(notes, DimensionUnlock.NETHER, NETHER_WORLD, NOW);
            DimensionGateRules.note(notes, DimensionUnlock.NETHER, OTHER_NETHER_WORLD, NOW + 10L);
            assertFalse(DimensionGateRules.retract(notes, DimensionUnlock.NETHER, NETHER_WORLD, NOW));
            assertTrue(DimensionGateRules.consume(notes, DimensionUnlock.NETHER, OTHER_NETHER_WORLD,
                    NOW + 20L));
        }

        @Test
        @DisplayName("retracting from a player with no ledger is harmless")
        void retractWithoutLedger() {
            assertFalse(DimensionGateRules.retract(null, DimensionUnlock.NETHER, NETHER_WORLD, NOW));
        }

        @Test
        @DisplayName("a note nothing consumed expires rather than covering a later arrival")
        void expires() {
            DimensionGateRules.note(notes, DimensionUnlock.NETHER, NETHER_WORLD, NOW);
            assertFalse(DimensionGateRules.consume(notes, DimensionUnlock.NETHER, NETHER_WORLD,
                    NOW + DimensionGateRules.DECISION_WINDOW_MILLIS));
        }

        @Test
        @DisplayName("a player with no ledger at all has decided nothing")
        void noLedgerIsNoCover() {
            assertFalse(DimensionGateRules.consume(null, DimensionUnlock.NETHER, NETHER_WORLD, NOW));
            assertFalse(DimensionGateRules.consume(Map.of(), DimensionUnlock.NETHER, NETHER_WORLD,
                    NOW));
        }

        @Test
        @DisplayName("a note replaces the one it supersedes rather than stacking behind it")
        void oneNotePerGate() {
            DimensionGateRules.note(notes, DimensionUnlock.NETHER, OTHER_NETHER_WORLD, NOW);
            DimensionGateRules.note(notes, DimensionUnlock.NETHER, NETHER_WORLD, NOW);
            assertEquals(1, notes.size());
            assertTrue(DimensionGateRules.consume(notes, DimensionUnlock.NETHER, NETHER_WORLD, NOW));
        }
    }

    @Nested
    @DisplayName("the rejection a player is shown")
    class Rejection {

        @Test
        @DisplayName("is the operator's configured message, verbatim")
        void usesTheConfiguredMessage() throws Exception {
            PluginConfig config = yaml("""
                    dimension-gates:
                      nether:
                        rejection-message: "<red>Not yet."
                    """);
            assertEquals("<red>Not yet.",
                    DimensionGateRules.gate(DimensionUnlock.NETHER, config).rejectionMessage());
        }

        @Test
        @DisplayName("carries the fail-open hint when a requirement could not be evaluated")
        void surfacesTheFallbackHint() {
            MilestoneRequirement requirement =
                    new MilestoneRequirement(List.of("minecraft:story/smelt_iron"), 0.0D, 0);
            PlayerProgressionSnapshot unresolvable = new PlayerProgressionSnapshot(
                    Set.of("minecraft:story/smelt_iron"), Set.of(),
                    Set.of("minecraft:story/smelt_iron"), 1.0D, 1L, true, 0L);

            EligibilityResult result = MilestoneEvaluator.evaluate(requirement, unresolvable);
            assertTrue(result.eligible(), "an unresolvable advancement fails open");
            assertTrue(DimensionGateRules.fallbackHint(result).isPresent(),
                    "and says so, rather than passing silently");
        }
    }

    @Nested
    @DisplayName("translating Bukkit's environment names")
    class Environments {

        @Test
        @DisplayName("the three vanilla constants map to the three vanilla kinds")
        void vanillaNames() {
            assertEquals(EnvironmentKind.OVERWORLD, EnvironmentKind.of("NORMAL"));
            assertEquals(EnvironmentKind.NETHER, EnvironmentKind.of("NETHER"));
            assertEquals(EnvironmentKind.THE_END, EnvironmentKind.of("THE_END"));
        }

        @Test
        @DisplayName("anything else, including nothing at all, is CUSTOM and ungated")
        void unknownNames() {
            assertEquals(EnvironmentKind.CUSTOM, EnvironmentKind.of("CUSTOM"));
            assertEquals(EnvironmentKind.CUSTOM, EnvironmentKind.of("A_DATAPACK_DIMENSION"));
            assertEquals(EnvironmentKind.CUSTOM, EnvironmentKind.of(null));
            assertFalse(EnvironmentKind.CUSTOM.isGatable());
            assertFalse(EnvironmentKind.OVERWORLD.isGatable());
            assertTrue(EnvironmentKind.NETHER.isGatable());
            assertTrue(EnvironmentKind.THE_END.isGatable());
        }
    }
}
