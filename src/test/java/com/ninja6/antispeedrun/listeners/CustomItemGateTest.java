package com.ninja6.antispeedrun.listeners;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryAction;
import org.bukkit.event.inventory.InventoryType.SlotType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import com.ninja6.antispeedrun.config.CustomGates;
import com.ninja6.antispeedrun.config.CustomGates.Restriction;
import com.ninja6.antispeedrun.config.CustomGates.Rule;
import com.ninja6.antispeedrun.gating.CustomItemReader;
import com.ninja6.antispeedrun.listeners.ItemGateRules.Gesture;
import com.ninja6.antispeedrun.listeners.ItemGateRules.Subject;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The custom item gate (#310): {@code pickup}, {@code withdraw} and {@code use} for
 * {@code custom-gates} rules.
 *
 * <p>The listener reads real stacks and cannot run off-server, so each decision it makes is pinned
 * here through the pieces it is built from: which stack a gesture moves ({@link ItemGateRules},
 * {@link InventoryGestures}, {@link TrimLockRules}), whether a rule refuses a player
 * ({@link CustomItemReader#missingPermission}), how deep storage is read
 * ({@link CustomItemReader#firstNested}) and what the player is told ({@link CustomGateRules}).
 */
class CustomItemGateTest {

    private static final Rule RELIC = rule("relic", "example.relic",
            Restriction.PICKUP, Restriction.WITHDRAW, Restriction.USE);
    private static final Rule CURSED = rule("cursed", "example.cursed", Restriction.WITHDRAW);

    private static Rule rule(String id, String permission, Restriction... restrict) {
        return new Rule(id, "example:" + id, Optional.empty(), Optional.empty(), permission,
                EnumSet.copyOf(Arrays.asList(restrict)));
    }

    private static Predicate<String> holds(String... permissions) {
        return Set.of(permissions)::contains;
    }

    /** What the listener does with one protected stack moved by one click: the rule that refuses it, or null. */
    private static Rule onClick(Gesture gesture, boolean clickedTop, List<Rule> slotMatches,
                                List<Rule> cursorMatches, Predicate<String> granted) {
        List<Rule> moving = switch (ItemGateRules.withdrawn(gesture, clickedTop)) {
            case CLICKED_SLOT -> slotMatches;
            case CURSOR -> cursorMatches;
            case NONE -> List.of();
        };
        return CustomItemReader.missingPermission(moving, Restriction.WITHDRAW, granted);
    }

    @Nested
    @DisplayName("withdraw, gesture by gesture")
    class Withdraw {

        @ParameterizedTest(name = "{0}")
        @EnumSource(Gesture.class)
        @DisplayName("from the container: refused exactly when the gesture moves the protected stack")
        void fromContainer(Gesture gesture) {
            boolean takes = switch (gesture) {
                case DIRECT, QUICK_MOVE, HOTBAR_SWAP, DROP, COLLECT_TO_CURSOR -> true;
                case DEPOSIT, INERT -> false;
            };
            List<Rule> protectedStack = List.of(RELIC);
            assertEquals(takes ? RELIC : null,
                    onClick(gesture, true, protectedStack, protectedStack, holds()), gesture.name());
            assertNull(onClick(gesture, true, protectedStack, protectedStack, holds("example.relic")),
                    "the permission allows every gesture: " + gesture);
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(Gesture.class)
        @DisplayName("from the player's own inventory: only collect-to-cursor, which gathers the whole view")
        void fromOwnInventory(Gesture gesture) {
            List<Rule> protectedStack = List.of(RELIC);
            Rule refused = onClick(gesture, false, protectedStack, protectedStack, holds());
            assertEquals(gesture == Gesture.COLLECT_TO_CURSOR ? RELIC : null, refused, gesture.name());
        }

        @Test
        @DisplayName("depositing a protected stack is never a withdrawal, so it can always be put away")
        void depositAllowed() {
            List<Rule> held = List.of(RELIC);
            assertNull(onClick(Gesture.DEPOSIT, true, List.of(), held, holds()));
            assertSame(Subject.NONE, ItemGateRules.withdrawn(Gesture.DEPOSIT, true));
        }

        @Test
        @DisplayName("an unrelated stack next to a protected one is taken freely")
        void unrelatedStack() {
            assertNull(onClick(Gesture.DIRECT, true, List.of(), List.of(), holds()));
            assertNull(onClick(Gesture.QUICK_MOVE, true, List.of(), List.of(), holds()));
        }

        @Test
        @DisplayName("every click the server can raise folds to a gesture, including number key and off-hand swap")
        void everyClickFolds() {
            for (InventoryAction action : InventoryAction.values()) {
                for (ClickType click : ClickType.values()) {
                    assertNotNull(InventoryGestures.of(action, click), action + " / " + click);
                }
            }
            assertSame(Gesture.HOTBAR_SWAP, InventoryGestures.of(InventoryAction.HOTBAR_SWAP, ClickType.NUMBER_KEY));
            assertSame(Gesture.HOTBAR_SWAP, InventoryGestures.of(InventoryAction.HOTBAR_SWAP, ClickType.SWAP_OFFHAND));
            assertSame(Gesture.COLLECT_TO_CURSOR,
                    InventoryGestures.of(InventoryAction.COLLECT_TO_CURSOR, ClickType.DOUBLE_CLICK));
        }

        @Test
        @DisplayName("taking out of a bundle names the bundle, from the slot or from the cursor")
        void bundleSource() {
            assertSame(Subject.CLICKED_SLOT, InventoryGestures.bundleSource(InventoryAction.PICKUP_FROM_BUNDLE));
            assertSame(Subject.CURSOR, InventoryGestures.bundleSource(InventoryAction.PLACE_FROM_BUNDLE));
            assertSame(Subject.NONE, InventoryGestures.bundleSource(InventoryAction.PICKUP_ALL_INTO_BUNDLE));
        }

        @Test
        @DisplayName("an Allay handing its item back is a withdrawal; handing it one is not")
        void allay() {
            assertSame(AllayHandoffRules.Transfer.RETURNED, AllayHandoffRules.transfer(false, true, true));
            assertSame(AllayHandoffRules.Transfer.GIVEN, AllayHandoffRules.transfer(true, false, true));
        }
    }

    @Nested
    @DisplayName("use and equip")
    class Use {

        @Test
        @DisplayName("a right click is a use, except a block item against a block, which is a placement")
        void rightClick() {
            assertTrue(CustomGateRules.rightClickIsUse(false, false));
            assertTrue(CustomGateRules.rightClickIsUse(false, true));
            assertTrue(CustomGateRules.rightClickIsUse(true, false));
            assertFalse(CustomGateRules.rightClickIsUse(true, true));
        }

        @Test
        @DisplayName("a melee hit or sweep is a use of the held item; thorns and other damage are not")
        void swing() {
            assertTrue(CustomGateRules.isSwing(true, false));
            assertTrue(CustomGateRules.isSwing(false, true));
            assertFalse(CustomGateRules.isSwing(false, false));
        }

        @Test
        @DisplayName("every click that equips names the stack it puts on")
        void equipRoutes() {
            assertSame(TrimLockRules.EquipSource.CURSOR, TrimLockRules.equipSource(SlotType.ARMOR,
                    InventoryAction.PLACE_ALL, ClickType.LEFT, true, true, false));
            assertSame(TrimLockRules.EquipSource.CURSOR, TrimLockRules.equipSource(SlotType.ARMOR,
                    InventoryAction.SWAP_WITH_CURSOR, ClickType.LEFT, false, false, false));
            assertSame(TrimLockRules.EquipSource.HOTBAR, TrimLockRules.equipSource(SlotType.ARMOR,
                    InventoryAction.HOTBAR_SWAP, ClickType.NUMBER_KEY, true, true, false));
            assertSame(TrimLockRules.EquipSource.OFF_HAND, TrimLockRules.equipSource(SlotType.ARMOR,
                    InventoryAction.HOTBAR_SWAP, ClickType.SWAP_OFFHAND, true, true, false));
            assertSame(TrimLockRules.EquipSource.CLICKED, TrimLockRules.equipSource(SlotType.CONTAINER,
                    InventoryAction.MOVE_TO_OTHER_INVENTORY, ClickType.SHIFT_LEFT, true, true, true));
            assertSame(TrimLockRules.EquipSource.NONE, TrimLockRules.equipSource(SlotType.ARMOR,
                    InventoryAction.PICKUP_ALL, ClickType.LEFT, true, true, false),
                    "taking armour off is not equipping it");
        }

        @Test
        @DisplayName("a rule without use does not refuse a use, and one with it does")
        void restrictionSelects() {
            assertSame(RELIC, CustomItemReader.missingPermission(List.of(RELIC), Restriction.USE, holds()));
            assertNull(CustomItemReader.missingPermission(List.of(CURSED), Restriction.USE, holds()));
            assertNull(CustomItemReader.missingPermission(List.of(CURSED), Restriction.PICKUP, holds()));
            assertSame(CURSED, CustomItemReader.missingPermission(List.of(CURSED), Restriction.WITHDRAW, holds()));
        }
    }

    @Nested
    @DisplayName("permissions")
    class Permissions {

        @Test
        @DisplayName("an item matching two rules needs both permissions")
        void twoRules() {
            List<Rule> both = List.of(RELIC, CURSED);
            assertSame(RELIC, CustomItemReader.missingPermission(both, Restriction.WITHDRAW, holds()));
            assertSame(CURSED, CustomItemReader.missingPermission(both, Restriction.WITHDRAW,
                    holds("example.relic")));
            assertSame(RELIC, CustomItemReader.missingPermission(both, Restriction.WITHDRAW,
                    holds("example.cursed")));
            assertNull(CustomItemReader.missingPermission(both, Restriction.WITHDRAW,
                    holds("example.relic", "example.cursed")));
        }

        @Test
        @DisplayName("losing the permission refuses use from then on; dropping and depositing stay open")
        void permissionLoss() {
            Set<String> granted = new HashSet<>(Set.of("example.relic"));
            assertNull(CustomItemReader.missingPermission(List.of(RELIC), Restriction.USE, granted::contains));
            granted.remove("example.relic");
            assertSame(RELIC, CustomItemReader.missingPermission(List.of(RELIC), Restriction.USE, granted::contains));
            assertSame(Gesture.DROP, InventoryGestures.of(InventoryAction.DROP_ALL_SLOT, ClickType.CONTROL_DROP));
            assertSame(Subject.NONE, ItemGateRules.withdrawn(Gesture.DROP, false),
                    "dropping from the player's own inventory is never refused");
            assertSame(Subject.NONE, ItemGateRules.withdrawn(Gesture.DEPOSIT, true));
        }

        @Test
        @DisplayName("an empty match list refuses nothing, whatever the player holds")
        void noMatch() {
            for (Restriction action : Restriction.values()) {
                assertNull(CustomItemReader.missingPermission(List.of(), action, holds()));
            }
        }
    }

    /** A stand-in for a stack that may hold others, so nesting is tested without a server. */
    private record Box(String name, List<Box> contents) {

        static Box item(String name) {
            return new Box(name, List.of());
        }

        static Box of(String name, Box... inside) {
            return new Box(name, new ArrayList<>(Arrays.asList(inside)));
        }
    }

    private static boolean holdsRelic(Box box, int depth) {
        return CustomItemReader.firstNested(box, Box::contents, depth, b -> b.name().equals("relic"));
    }

    @Nested
    @DisplayName("nested storage")
    class Nesting {

        @Test
        @DisplayName("a protected item is found inside a bundle in a shulker box in a bundle")
        void found() {
            Box deep = Box.of("bundle", Box.of("shulker", Box.of("bundle", Box.item("relic"))));
            assertTrue(holdsRelic(deep, CustomItemReader.MAX_NESTING));
            assertTrue(holdsRelic(Box.item("relic"), 0), "the stack itself is level zero");
        }

        @Test
        @DisplayName("the walk stops at the fixed depth")
        void bounded() {
            Box inside = Box.item("relic");
            for (int level = 0; level < CustomItemReader.MAX_NESTING; level++) {
                inside = Box.of("shulker", inside);
            }
            assertTrue(holdsRelic(inside, CustomItemReader.MAX_NESTING), "exactly at the limit");
            assertFalse(holdsRelic(Box.of("bundle", inside), CustomItemReader.MAX_NESTING), "one past it");
        }

        @Test
        @DisplayName("unrelated items and empty slots are not refused, even beside a protected one")
        void unrelated() {
            Box box = Box.of("shulker", Box.item("dirt"), null, Box.item("relic"));
            assertTrue(holdsRelic(box, CustomItemReader.MAX_NESTING), "the container holding it is");
            for (Box inside : box.contents()) {
                if (inside != null && !inside.name().equals("relic")) {
                    assertFalse(holdsRelic(inside, CustomItemReader.MAX_NESTING), inside.name());
                }
            }
            assertFalse(holdsRelic(Box.of("shulker", Box.item("dirt")), CustomItemReader.MAX_NESTING));
        }
    }

    @Nested
    @DisplayName("feedback")
    class Feedback {

        @Test
        @DisplayName("each restriction has its own words")
        void verbs() {
            Set<String> seen = new HashSet<>();
            for (Restriction action : Restriction.values()) {
                assertTrue(seen.add(CustomGateRules.verb(action)), action.name());
            }
            assertEquals("pick up", CustomGateRules.verb(Restriction.PICKUP));
            assertEquals("take", CustomGateRules.verb(Restriction.WITHDRAW));
            assertEquals("use", CustomGateRules.verb(Restriction.USE));
        }

        @Test
        @DisplayName("the default message renders the action and the item's name, tags in the name shown as text")
        void renders() {
            String line = CustomGateRules.rejection(CustomGates.DEFAULT_REJECTION, Restriction.WITHDRAW);
            Component rendered = MiniMessage.miniMessage().deserialize(line,
                    Placeholder.component(CustomGateRules.ITEM_TAG, Component.text("<red>Relic")));
            assertEquals("🔒 You do not have permission to take <red>Relic.",
                    PlainTextComponentSerializer.plainText().serialize(rendered));
        }

        @Test
        @DisplayName("refusals are throttled per rule and per action")
        void keys() {
            Set<String> keys = new HashSet<>();
            for (Rule rule : List.of(RELIC, CURSED)) {
                for (Restriction action : Restriction.values()) {
                    assertTrue(keys.add(CustomGateRules.feedbackKey(rule, action)), rule.id() + " " + action);
                }
            }
        }

        @Test
        @DisplayName("a second refusal inside the item gate's cooldown is not announced")
        void cooldown() {
            assertTrue(ItemGateRules.shouldNotify(10_000, 0, 3_000));
            assertFalse(ItemGateRules.shouldNotify(11_000, 10_000, 3_000));
            assertTrue(ItemGateRules.shouldNotify(13_000, 10_000, 3_000));
        }
    }

    @Nested
    @DisplayName("subscriptions")
    class Subscriptions {

        private static final Map<String, EventPriority> PRIORITY = Map.ofEntries(
                Map.entry("onAttemptPickup", EventPriority.HIGH),
                Map.entry("onPickupProjectile", EventPriority.HIGH),
                Map.entry("onInventoryClick", EventPriority.HIGH),
                Map.entry("onEquipDrag", EventPriority.HIGH),
                Map.entry("onTradeSelect", EventPriority.HIGH),
                Map.entry("onArmorStandManipulate", EventPriority.HIGH),
                Map.entry("onItemFrameChange", EventPriority.HIGH),
                Map.entry("onInteractEntity", EventPriority.LOWEST),
                Map.entry("onUse", EventPriority.LOWEST),
                Map.entry("onAttack", EventPriority.LOWEST),
                Map.entry("onBreakWith", EventPriority.LOWEST),
                Map.entry("onDispenseArmor", EventPriority.HIGH));

        @Test
        @DisplayName("every handler runs at its priority; only the right click sees cancelled events")
        void priorities() {
            Set<String> found = new HashSet<>();
            for (Method method : CustomItemGateListener.class.getDeclaredMethods()) {
                EventHandler handler = method.getAnnotation(EventHandler.class);
                if (handler == null) {
                    continue;
                }
                found.add(method.getName());
                assertEquals(PRIORITY.get(method.getName()), handler.priority(), method.getName());
                assertEquals(!method.getName().equals("onUse"), handler.ignoreCancelled(), method.getName());
            }
            assertEquals(PRIORITY.keySet(), found);
        }

        @Test
        @DisplayName("nothing listens to a drop, a block placement or an automated move")
        void neverRefused() {
            Set<String> events = new HashSet<>();
            for (Method method : CustomItemGateListener.class.getDeclaredMethods()) {
                if (method.isAnnotationPresent(EventHandler.class)) {
                    Class<?> type = method.getParameterTypes()[0];
                    assertTrue(Event.class.isAssignableFrom(type), method.getName());
                    events.add(type.getSimpleName());
                }
            }
            for (String never : List.of("PlayerDropItemEvent", "BlockPlaceEvent", "InventoryMoveItemEvent",
                    "InventoryPickupItemEvent", "EntityPickupItemEvent", "BlockDispenseEvent")) {
                assertFalse(events.contains(never), never);
            }
        }
    }
}
