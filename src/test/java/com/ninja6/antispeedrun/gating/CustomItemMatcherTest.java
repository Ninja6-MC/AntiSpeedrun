package com.ninja6.antispeedrun.gating;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.ninja6.antispeedrun.config.CustomGates;
import com.ninja6.antispeedrun.config.CustomGates.Restriction;
import com.ninja6.antispeedrun.config.CustomGates.Rule;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CustomItemMatcherTest {

    /** An item as the matcher sees it: its persistent data and its model. */
    private record Item(Map<String, Object> data, String model) {
        static Item of(String model, Object... keysAndValues) {
            LinkedHashMap<String, Object> data = new LinkedHashMap<>();
            for (int i = 0; i < keysAndValues.length; i += 2) {
                data.put((String) keysAndValues[i], keysAndValues[i + 1]);
            }
            return new Item(data, model);
        }
    }

    /** Reads fixtures, and counts every value and model read so the cheap path can be checked. */
    private static final class Reader implements CustomItemMatcher.IdentityReader<Item, String> {
        final List<String> reads = new ArrayList<>();

        @Override
        public boolean has(Item item, String key) {
            return item.data().containsKey(key);
        }

        @Override
        public String stringValue(Item item, String key) {
            reads.add("value " + key);
            return item.data().get(key) instanceof String text ? text : null;
        }

        @Override
        public String itemModel(Item item) {
            reads.add("model");
            return item.model();
        }
    }

    private static Rule rule(String id, String key, String value, String model) {
        return new Rule(id, key, Optional.ofNullable(value), Optional.ofNullable(model), "perm." + id,
                EnumSet.allOf(Restriction.class));
    }

    private static CustomItemMatcher<Item, String> matcher(Reader reader, Rule... rules) {
        return CustomItemMatcher.compile(new CustomGates(true, List.of(rules)), Function.identity(),
                reader);
    }

    private static final Rule ANY = rule("any", "x:token", null, null);
    private static final Rule RELIC = rule("relic", "x:id", "relic", null);
    private static final Rule GOLD_RELIC = rule("gold_relic", "x:id", "gold", "x:gold_relic");
    private static final Rule GOLD_PLAIN = rule("gold_plain", "x:id", "gold", "minecraft:gold");

    @Test
    @DisplayName("matches on the key alone, any value of any type")
    void matchesOnKey() {
        CustomItemMatcher<Item, String> matcher = matcher(new Reader(), ANY);
        assertEquals(List.of(ANY), matcher.matches(Item.of(null, "x:token", 7)));
        assertEquals(List.of(ANY), matcher.matches(Item.of(null, "x:token", "anything")));
        assertEquals(List.of(), matcher.matches(Item.of(null, "x:other", "anything")));
    }

    @Test
    @DisplayName("matches on the key, the value and the model")
    void matchesOnValueAndModel() {
        CustomItemMatcher<Item, String> matcher = matcher(new Reader(), RELIC, GOLD_RELIC, GOLD_PLAIN);
        assertEquals(List.of(RELIC), matcher.matches(Item.of("x:whatever", "x:id", "relic")));
        assertEquals(List.of(GOLD_RELIC), matcher.matches(Item.of("x:gold_relic", "x:id", "gold")));
        assertEquals(List.of(GOLD_PLAIN), matcher.matches(Item.of("minecraft:gold", "x:id", "gold")));
        assertEquals(List.of(), matcher.matches(Item.of("x:other", "x:id", "gold")));
        assertEquals(List.of(), matcher.matches(Item.of(null, "x:id", "gold")));
        assertEquals(List.of(), matcher.matches(Item.of("x:gold_relic", "x:id", 5)));
        assertEquals(List.of(), matcher.matches(Item.of(null, "x:id", "other")));
    }

    @Test
    @DisplayName("an item carrying two configured keys matches both rules, in key order")
    void severalKeys() {
        CustomItemMatcher<Item, String> matcher = matcher(new Reader(), RELIC, ANY);
        List<Rule> both = matcher.matches(Item.of(null, "x:token", 1, "x:id", "relic"));
        assertEquals(List.of(RELIC, ANY), both);
        assertThrows(UnsupportedOperationException.class, both::clear);
        assertEquals(List.of(ANY), matcher.matches(Item.of(null, "x:token", 1, "x:id", "nope")));

        // Rules sharing a key are grouped under its first appearance, so a split key comes first.
        Rule later = rule("later", "x:id", "later", null);
        assertEquals(List.of(later, ANY), matcher(new Reader(), RELIC, ANY, later)
                .matches(Item.of(null, "x:token", 1, "x:id", "later")));
    }

    @Test
    @DisplayName("an item without any configured key reads no value or model and gets the shared empty list")
    void cheapPath() {
        Reader reader = new Reader();
        CustomItemMatcher<Item, String> matcher = matcher(reader, RELIC, GOLD_RELIC, ANY);
        assertSame(List.of(), matcher.matches(Item.of("x:gold_relic", "minecraft:custom_data", "relic")));
        assertEquals(List.of(), reader.reads);
    }

    @Test
    @DisplayName("the value and model are read only when a rule of that key needs them")
    void readsOnlyWhatIsNeeded() {
        Reader reader = new Reader();
        matcher(reader, ANY).matches(Item.of("x:m", "x:token", "v"));
        assertEquals(List.of(), reader.reads);

        matcher(reader, RELIC).matches(Item.of("x:m", "x:id", "relic"));
        assertEquals(List.of("value x:id"), reader.reads);
    }

    @Test
    @DisplayName("a disabled or empty section matches nothing and asks nothing")
    void disabledMatchesNothing() {
        Reader reader = new Reader();
        CustomItemMatcher<Item, String> disabled = CustomItemMatcher.compile(
                new CustomGates(false, List.of(ANY)), Function.identity(), reader);
        assertTrue(disabled.isEmpty());
        assertSame(List.of(), disabled.matches(Item.of("x:m", "x:token", "v")));
        assertTrue(CustomItemMatcher.compile(CustomGates.DISABLED, Function.identity(), reader).isEmpty());
        assertFalse(matcher(reader, ANY).isEmpty());
        assertEquals(List.of(), reader.reads);
    }

    @Test
    @DisplayName("compiling fails loudly when a validated key has no runtime key")
    void missingKey() {
        assertThrows(NullPointerException.class, () -> CustomItemMatcher.compile(
                new CustomGates(true, List.of(ANY)), key -> null, new Reader()));
    }

    @Test
    @DisplayName("matches contains no allocating instruction")
    void noAllocationInMatches() throws Exception {
        // Byte by byte, as in ItemGateTableStructureTest: it can only over-report, never miss.
        byte[] code = ClassFiles.bytecodeOf(CustomItemMatcher.class, "matches");
        assertTrue(code.length > 0 && code.length < 64,
                "matches should be a short loop, found " + code.length + " bytes");
        for (byte instruction : code) {
            int opcode = instruction & 0xFF;
            assertFalse(ItemGateTableStructureTest.ALLOCATING.containsKey(opcode),
                    "matches contains " + ItemGateTableStructureTest.ALLOCATING.get(opcode)
                            + ". It runs for every item a gated action sees and must allocate "
                            + "nothing when the item carries no configured key; move the work into "
                            + "collect or compile.");
        }

        // Guards the guard: collect allocates, so the same scan must find something there.
        boolean allocatesSomewhere = false;
        for (byte instruction : ClassFiles.bytecodeOf(CustomItemMatcher.class, "collect")) {
            allocatesSomewhere |= ItemGateTableStructureTest.ALLOCATING.containsKey(instruction & 0xFF);
        }
        assertTrue(allocatesSomewhere, "the bytecode scan is not actually reading anything");
    }
}
