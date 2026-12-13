package com.ninja6.antispeedrun.config;

import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.ninja6.antispeedrun.config.CustomGates.Restriction;
import com.ninja6.antispeedrun.config.CustomGates.Rule;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CustomGatesConfigTest {

    private static PluginConfig load(Map<String, Object> section) throws ConfigLoadException {
        return PluginConfig.from(MapConfigSection.of(Map.of("custom-gates", section)));
    }

    private static Map<String, Object> enabled(Map<String, Object> rules) {
        return Map.of("enabled", true, "rules", rules);
    }

    private static Map<String, Object> rules(Object... idsAndRules) {
        Map<String, Object> rules = new LinkedHashMap<>();
        for (int i = 0; i < idsAndRules.length; i += 2) {
            rules.put((String) idsAndRules[i], idsAndRules[i + 1]);
        }
        return rules;
    }

    private static String failure(Map<String, Object> section) {
        return assertThrows(UnenforceableGateException.class, () -> load(section)).getMessage();
    }

    private static List<String> customWarnings(PluginConfig config) {
        return config.warnings().stream().filter(w -> w.contains("custom-gates")).toList();
    }

    @Test
    @DisplayName("an absent section is disabled, has no rules and warns about nothing")
    void absentSectionIsDisabled() throws Exception {
        PluginConfig config = PluginConfig.from(MapConfigSection.of(Map.of()));
        assertEquals(CustomGates.DISABLED, config.customGates());
        assertEquals(List.of(), customWarnings(config));
        assertEquals(CustomGates.DISABLED, PluginConfig.defaults().customGates());
    }

    @Test
    @DisplayName("a disabled section with valid rules keeps them but stays disabled")
    void disabledSectionWithValidRules() throws Exception {
        PluginConfig config = load(Map.of("enabled", false, "rules", rules(
                "relic", Map.of("pdc-key", "examplecore:item_id", "permission", "example.relic"))));
        assertFalse(config.customGates().enabled());
        assertEquals(List.of("relic"), config.customGates().rules().stream().map(Rule::id).toList());
        assertEquals(List.of(), customWarnings(config));
    }

    @Test
    @DisplayName("a full rule parses exactly as written, model namespace filled in")
    void parsesAFullRule() throws Exception {
        CustomGates gates = load(enabled(rules(
                "relic", Map.of("pdc-key", "examplecore:item_id", "pdc-value", "ancient_relic",
                        "item-model", "relic_model", "permission", "example.relic",
                        "restrict", List.of("pickup", "USE", " place "))))).customGates();
        assertTrue(gates.enabled());
        assertEquals(List.of(new Rule("relic", "examplecore:item_id", Optional.of("ancient_relic"),
                Optional.of("minecraft:relic_model"), "example.relic",
                EnumSet.of(Restriction.PICKUP, Restriction.USE, Restriction.PLACE))), gates.rules());
        assertTrue(gates.rules().get(0).restricts(Restriction.USE));
        assertFalse(gates.rules().get(0).restricts(Restriction.BREAK));
    }

    @Test
    @DisplayName("restrict defaults to every action, and value and model to any")
    void defaults() throws Exception {
        Rule rule = load(enabled(rules("relic",
                Map.of("pdc-key", "examplecore:item_id", "permission", "example.relic"))))
                .customGates().rules().get(0);
        assertEquals(EnumSet.allOf(Restriction.class), rule.restrictions());
        assertEquals(Optional.empty(), rule.pdcValue());
        assertEquals(Optional.empty(), rule.itemModel());
    }

    @Test
    @DisplayName("rules keep document order")
    void keepsDocumentOrder() throws Exception {
        CustomGates gates = load(enabled(rules(
                "b", Map.of("pdc-key", "x:b", "permission", "p.b"),
                "a", Map.of("pdc-key", "x:a", "permission", "p.a")))).customGates();
        assertEquals(List.of("b", "a"), gates.rules().stream().map(Rule::id).toList());
    }

    @Test
    @DisplayName("enabled with no rules loads and says that nothing is gated")
    void enabledWithoutRules() throws Exception {
        PluginConfig config = load(Map.of("enabled", true));
        assertTrue(config.customGates().enabled());
        assertTrue(customWarnings(config).stream().anyMatch(w -> w.contains("no rules")),
                config.warnings().toString());
    }

    @Test
    @DisplayName("every invalid field fails the load and names its rule")
    void invalidFieldsNameTheirRule() {
        Map<String, Map<String, Object>> cases = new LinkedHashMap<>();
        cases.put("pdc-key is required", Map.of("permission", "p"));
        cases.put("is not a namespace:key", Map.of("pdc-key", "item_id", "permission", "p"));
        cases.put("is not a namespace:key ", Map.of("pdc-key", "Example:Item", "permission", "p"));
        cases.put("pdc-value must be a non-blank", Map.of("pdc-key", "x:y", "pdc-value", " ",
                "permission", "p"));
        cases.put("item-model", Map.of("pdc-key", "x:y", "item-model", "Bad Model", "permission", "p"));
        cases.put("permission is required", Map.of("pdc-key", "x:y"));
        cases.put("permission is required ", Map.of("pdc-key", "x:y", "permission", "  "));
        cases.put("contains whitespace", Map.of("pdc-key", "x:y", "permission", "a b"));
        cases.put("unknown restriction \"fly\"", Map.of("pdc-key", "x:y", "permission", "p",
                "restrict", List.of("pickup", "fly")));
        cases.put("restrict is empty", Map.of("pdc-key", "x:y", "permission", "p",
                "restrict", List.of()));
        cases.put("restrict must be a list", Map.of("pdc-key", "x:y", "permission", "p",
                "restrict", "pickup"));
        for (Map.Entry<String, Map<String, Object>> c : cases.entrySet()) {
            String message = failure(enabled(rules("broken_rule", c.getValue())));
            assertTrue(message.contains("rule \"broken_rule\""), message);
            assertTrue(message.contains(c.getKey().trim()), c.getKey() + " -> " + message);
            assertTrue(message.contains("has NOT been applied"), message);
        }
    }

    @Test
    @DisplayName("a value YAML did not read as a string fails the load instead of being converted")
    void nonStringValuesFail() {
        Map<String, Object> cases = new LinkedHashMap<>();
        cases.put("pdc-value", Boolean.TRUE);   // pdc-value: yes
        cases.put("pdc-value ", 7);             // pdc-value: 007
        cases.put("pdc-value  ", 1000.0D);      // pdc-value: 1e3
        cases.put("item-model", 7);
        cases.put("permission", 7);
        cases.put("pdc-key", 7);
        for (Map.Entry<String, Object> c : cases.entrySet()) {
            Map<String, Object> rule = new LinkedHashMap<>(Map.of("pdc-key", "x:y", "permission", "p"));
            rule.put(c.getKey().trim(), c.getValue());
            String message = failure(enabled(rules("typed", rule)));
            assertTrue(message.contains("rule \"typed\": " + c.getKey().trim() + " must be a string"),
                    message);
            assertTrue(message.contains("put the value in quotes"), message);
        }
    }

    @Test
    @DisplayName("a rule that is not a section, and rules that are not a section, fail the load")
    void malformedShapes() {
        assertTrue(failure(enabled(rules("lonely", "examplecore:item_id")))
                .contains("rule \"lonely\" must be a section"));
        assertTrue(failure(Map.of("enabled", true, "rules", List.of("a")))
                .contains("rules must be a section"));
    }

    @Test
    @DisplayName("every problem is reported in one message")
    void collectsEveryProblem() {
        String message = failure(enabled(rules(
                "first", Map.of("pdc-key", "nope", "permission", "p"),
                "second", Map.of("pdc-key", "x:y"))));
        assertTrue(message.contains("rule \"first\""), message);
        assertTrue(message.contains("rule \"second\""), message);
    }

    @Test
    @DisplayName("two rules one item could match are a duplicate identity")
    void overlappingRulesFail() {
        Map<String, Object> plain = Map.of("pdc-key", "x:id", "permission", "p.one");
        Map<String, Object> valued = Map.of("pdc-key", "x:id", "pdc-value", "relic", "permission", "p.two");
        Map<String, Object> modelled = Map.of("pdc-key", "x:id", "pdc-value", "relic",
                "item-model", "minecraft:relic", "permission", "p.three");
        Map<String, Object> shortModel = Map.of("pdc-key", "x:id", "pdc-value", "relic",
                "item-model", "relic", "permission", "p.four");

        String same = failure(enabled(rules("one", plain, "two", plain)));
        assertTrue(same.contains("rules \"one\" and \"two\" both match"), same);
        assertTrue(failure(enabled(rules("any", plain, "relic", valued)))
                .contains("rules \"any\" and \"relic\""));
        assertTrue(failure(enabled(rules("relic", valued, "modelled", modelled)))
                .contains("rules \"relic\" and \"modelled\""));
        assertTrue(failure(enabled(rules("modelled", modelled, "short", shortModel)))
                .contains("rules \"modelled\" and \"short\""));
    }

    @Test
    @DisplayName("rules told apart by key, value or model load together")
    void distinctRulesLoad() throws Exception {
        CustomGates gates = load(enabled(rules(
                "a", Map.of("pdc-key", "x:id", "pdc-value", "a", "permission", "p.a"),
                "b", Map.of("pdc-key", "x:id", "pdc-value", "b", "permission", "p.b"),
                "c", Map.of("pdc-key", "x:id", "pdc-value", "c", "item-model", "x:c", "permission", "p.c"),
                "d", Map.of("pdc-key", "x:other", "permission", "p.d")))).customGates();
        assertEquals(4, gates.rules().size());
    }

    @Test
    @DisplayName("while disabled, problems are warnings and no rule is kept")
    void disabledProblemsWarn() throws Exception {
        PluginConfig config = load(Map.of("enabled", false, "rules", rules(
                "broken_rule", Map.of("pdc-key", "nope"),
                "good", Map.of("pdc-key", "x:y", "permission", "p"))));
        assertEquals(CustomGates.DISABLED, config.customGates());
        List<String> warnings = customWarnings(config);
        assertEquals(2, warnings.size(), warnings.toString());
        assertTrue(warnings.stream().allMatch(w -> w.contains("rule \"broken_rule\"")
                && w.contains("Ignored because custom-gates is disabled")), warnings.toString());
    }

    @Test
    @DisplayName("unknown keys warn and do not fail")
    void unknownKeysWarn() throws Exception {
        PluginConfig config = load(enabled(rules("relic",
                Map.of("pdc-key", "x:y", "permission", "p", "colour", "red"))));
        assertEquals(1, config.customGates().rules().size());
        assertTrue(config.warnings().stream().anyMatch(w -> w.contains("colour")),
                config.warnings().toString());
    }

    @Test
    @DisplayName("the rule's collections cannot be changed")
    void immutable() throws Exception {
        CustomGates gates = load(enabled(rules("relic", Map.of("pdc-key", "x:y", "permission", "p"))))
                .customGates();
        Rule rule = gates.rules().get(0);
        assertThrows(UnsupportedOperationException.class, () -> gates.rules().clear());
        assertThrows(UnsupportedOperationException.class, () -> rule.restrictions().clear());
        assertSame(Restriction.PICKUP, Restriction.valueOf("PICKUP"));
        assertEquals("withdraw", Restriction.WITHDRAW.configName());
    }

    @Test
    @DisplayName("the rejection message defaults, is kept as written, and falls back when malformed")
    void rejectionMessage() throws Exception {
        assertEquals(CustomGates.DEFAULT_REJECTION, CustomGates.DISABLED.rejectionMessage());
        assertEquals(CustomGates.DEFAULT_REJECTION, load(enabled(rules("relic",
                Map.of("pdc-key", "x:y", "permission", "p")))).customGates().rejectionMessage());

        PluginConfig written = load(Map.of("enabled", true, "rejection-message", "<gold>No {ACTION} for {ITEM}.",
                "rules", rules("relic", Map.of("pdc-key", "x:y", "permission", "p"))));
        assertEquals("<gold>No {ACTION} for {ITEM}.", written.customGates().rejectionMessage());
        assertEquals(List.of(), customWarnings(written));

        PluginConfig legacy = load(Map.of("enabled", true, "rejection-message", "\u00a7cNo.",
                "rules", rules("relic", Map.of("pdc-key", "x:y", "permission", "p"))));
        assertEquals(CustomGates.DEFAULT_REJECTION, legacy.customGates().rejectionMessage());
        assertTrue(legacy.warnings().stream().anyMatch(w -> w.contains("custom-gates.rejection-message")),
                legacy.warnings().toString());
        assertEquals(1, legacy.customGates().rules().size(), "a bad message does not drop the rules");
    }
}
