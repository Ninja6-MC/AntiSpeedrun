package com.ninja6.antispeedrun.listeners;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.bukkit.ExplosionResult;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockState;
import org.bukkit.block.PistonMoveReaction;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockBurnEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockFadeEvent;
import org.bukkit.event.block.BlockFromToEvent;
import org.bukkit.event.block.BlockMultiPlaceEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.block.LeavesDecayEvent;
import org.bukkit.event.block.TNTPrimeEvent;
import org.bukkit.event.entity.EntityChangeBlockEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.destroystokyo.paper.event.block.BlockDestroyEvent;
import com.ninja6.antispeedrun.config.CustomGates;
import com.ninja6.antispeedrun.config.CustomGates.Restriction;
import com.ninja6.antispeedrun.config.CustomGates.Rule;
import com.ninja6.antispeedrun.gating.CustomItemReader;
import com.ninja6.antispeedrun.storage.CustomBlockLedger.Entry;
import com.ninja6.antispeedrun.storage.CustomBlockRegistry;

import io.papermc.paper.persistence.PersistentDataContainerView;
import io.papermc.paper.threadedregions.scheduler.RegionScheduler;

/**
 * The custom block gates and record against a small world of proxies (#311): blocks, chunk
 * containers and region ownership are all real enough for the registry's own code to run.
 */
class CustomBlockListenerTest {

    // -------------------------------------------------------------------------------------------
    // The world
    // -------------------------------------------------------------------------------------------

    private record Pos(int x, int y, int z) {
        Pos plus(BlockFace face) {
            return new Pos(x + face.getModX(), y + face.getModY(), z + face.getModZ());
        }
    }

    /** What each chunk saves: its persistent data, by chunk. Survives an unload and a restart. */
    private Map<Long, Map<NamespacedKey, Object>> saved = new HashMap<>();
    private final Map<Pos, Material> blocks = new HashMap<>();
    /** Chunks another region owns. */
    private final Set<Long> foreign = new HashSet<>();
    private final List<Runnable> scheduled = new ArrayList<>();

    private static long chunk(int chunkX, int chunkZ) {
        return ((long) chunkX << 32) | (chunkZ & 0xFFFFFFFFL);
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return (T) Proxy.newProxyInstance(CustomBlockListenerTest.class.getClassLoader(),
                new Class<?>[] {type}, (self, method, args) -> switch (method.getName()) {
                    case "equals" -> self == args[0];
                    case "hashCode" -> System.identityHashCode(self);
                    case "toString" -> type.getSimpleName();
                    default -> handler.invoke(self, method, args);
                });
    }

    private PersistentDataContainer chunkContainer(long key) {
        return proxy(PersistentDataContainer.class, (self, method, args) -> {
            Map<NamespacedKey, Object> data = saved.computeIfAbsent(key, k -> new HashMap<>());
            return switch (method.getName()) {
                case "get" -> data.get(args[0]);
                case "has" -> data.containsKey(args[0]);
                case "set" -> {
                    // Stored as a copy, as the chunk serialises it.
                    data.put((NamespacedKey) args[0], args[2] instanceof int[] cells ? cells.clone()
                            : List.copyOf((List<?>) args[2]));
                    yield null;
                }
                case "remove" -> {
                    data.remove(args[0]);
                    yield null;
                }
                default -> throw new AssertionError(method.getName());
            };
        });
    }

    private final World world = proxy(World.class, (self, method, args) -> switch (method.getName()) {
        case "getChunkAt" -> {
            long key = chunk((int) args[0], (int) args[1]);
            yield proxy(org.bukkit.Chunk.class, (c, m, a) -> switch (m.getName()) {
                case "getPersistentDataContainer" -> chunkContainer(key);
                default -> throw new AssertionError(m.getName());
            });
        }
        default -> throw new AssertionError(method.getName());
    });

    private final RegionScheduler regions = proxy(RegionScheduler.class, (self, method, args) -> {
        assertEquals("execute", method.getName());
        assertTrue(foreign.contains(chunk((int) args[2], (int) args[3])), "scheduled on the owner");
        scheduled.add((Runnable) args[4]);
        return null;
    });

    private final Server server = proxy(Server.class, (self, method, args) -> switch (method.getName()) {
        case "isOwnedByCurrentRegion" -> !foreign.contains(chunk((int) args[1], (int) args[2]));
        case "getRegionScheduler" -> regions;
        default -> throw new AssertionError(method.getName());
    });

    private final Plugin plugin = proxy(Plugin.class, (self, method, args) -> switch (method.getName()) {
        case "getName" -> "AntiSpeedrun";
        case "getServer" -> server;
        default -> throw new AssertionError(method.getName());
    });

    private Block block(int x, int y, int z) {
        return block(new Pos(x, y, z));
    }

    private Block block(Pos at) {
        return proxy(Block.class, (self, method, args) -> switch (method.getName()) {
            case "getWorld" -> world;
            case "getX" -> at.x();
            case "getY" -> at.y();
            case "getZ" -> at.z();
            case "getType" -> type(at);
            case "isEmpty" -> type(at) == Material.AIR;
            case "isLiquid" -> type(at) == Material.WATER || type(at) == Material.LAVA;
            case "getRelative" -> block(at.plus((BlockFace) args[0]));
            case "getPistonMoveReaction" -> type(at) == Material.WHITE_CARPET ? PistonMoveReaction.BREAK
                    : PistonMoveReaction.MOVE;
            case "getLocation" -> new Location(world, at.x(), at.y(), at.z());
            default -> throw new AssertionError(method.getName());
        });
    }

    private Material type(Pos at) {
        return blocks.getOrDefault(at, Material.AIR);
    }

    private BlockState state(Block block) {
        return state(block, null);
    }

    /** The state a placement replaced, which had {@code type}. */
    private BlockState state(Block block, Material type) {
        return proxy(BlockState.class, (self, method, args) -> switch (method.getName()) {
            case "getBlock" -> block;
            case "getType" -> type;
            default -> throw new AssertionError(method.getName());
        });
    }

    private static BlockData data(Material material) {
        return proxy(BlockData.class, (self, method, args) -> switch (method.getName()) {
            case "getMaterial" -> material;
            default -> throw new AssertionError(method.getName());
        });
    }

    private static final Entity ENTITY = proxy(Entity.class, (self, method, args) -> {
        throw new AssertionError(method.getName());
    });

    // -------------------------------------------------------------------------------------------
    // Players and items
    // -------------------------------------------------------------------------------------------

    private final List<Object> told = new ArrayList<>();

    private Player player(String... permissions) {
        Set<String> held = Set.of(permissions);
        return proxy(Player.class, (self, method, args) -> switch (method.getName()) {
            case "hasPermission" -> held.contains((String) args[0]);
            case "sendActionBar" -> {
                told.add(args[0]);
                yield null;
            }
            default -> throw new AssertionError(method.getName());
        });
    }

    /** A stack carrying persistent data and, optionally, an item model. */
    private static final class TestStack extends ItemStack {
        private final Material type;
        private final Map<NamespacedKey, String> data;

        TestStack(Material type, Map<NamespacedKey, String> data) {
            this.type = type;
            this.data = data;
        }

        @Override public Material getType() { return type; }
        @Override public boolean isEmpty() { return type == Material.AIR; }
        @Override public boolean hasItemMeta() { return !data.isEmpty(); }
        @Override public ItemMeta getItemMeta() {
            return proxy(ItemMeta.class, (self, method, args) -> switch (method.getName()) {
                case "hasItemModel" -> false;
                default -> throw new AssertionError(method.getName());
            });
        }
        @Override public PersistentDataContainerView getPersistentDataContainer() {
            return proxy(PersistentDataContainerView.class, (self, method, args) -> switch (method.getName()) {
                case "has" -> data.containsKey(args[0]);
                case "get" -> data.get(args[0]);
                default -> throw new AssertionError(method.getName());
            });
        }
        @Override public ItemStack clone() { return new TestStack(type, data); }
    }

    private static final NamespacedKey ID = NamespacedKey.fromString("shop:id");

    private static ItemStack custom(Material type, String id) {
        return new TestStack(type, Map.of(ID, id));
    }

    private static ItemStack plain(Material type) {
        return new TestStack(type, Map.of());
    }

    // -------------------------------------------------------------------------------------------
    // Rules and the plugin
    // -------------------------------------------------------------------------------------------

    private static Rule rule(String id, String value, Restriction... restrictions) {
        return new Rule(id, "shop:id", Optional.of(value), Optional.empty(), "perm." + id,
                restrictions.length == 0 ? EnumSet.allOf(Restriction.class) : Set.of(restrictions));
    }

    private CustomGates gates = new CustomGates(true, List.of(rule("gem", "gem"), rule("lamp", "lamp")));
    private CustomBlockRegistry registry = new CustomBlockRegistry(plugin);
    private CustomBlockListener listener = listener();

    private CustomBlockListener listener() {
        // Material#isInteractable reads the server's registry; a barrel is the one block used here.
        return new CustomBlockListener(registry, () -> gates,
                material -> material == Material.BARREL);
    }

    /** The server restarting: nothing kept but what the chunks saved. */
    private void restart() {
        Map<Long, Map<NamespacedKey, Object>> copy = new HashMap<>();
        saved.forEach((key, data) -> copy.put(key, new HashMap<>(data)));
        saved = copy;
        registry = new CustomBlockRegistry(plugin);
        listener = listener();
    }

    private Entry recorded(int x, int y, int z) {
        return registry.get(block(x, y, z));
    }

    // -------------------------------------------------------------------------------------------
    // Driving events as the server does: the block changes, then HIGH, then MONITOR
    // -------------------------------------------------------------------------------------------

    private BlockPlaceEvent place(Player who, ItemStack item, int x, int y, int z) {
        Pos at = new Pos(x, y, z);
        Material before = type(at);
        blocks.put(at, item.getType());
        Block placed = block(at);
        BlockPlaceEvent event = new BlockPlaceEvent(placed, state(placed, before), block(x, y - 1, z), item, who,
                true, EquipmentSlot.HAND);
        listener.onPlace(event);
        if (event.isCancelled()) {
            blocks.put(at, before);
        } else {
            listener.onPlaced(event);
        }
        return event;
    }

    private BlockBreakEvent breakBlock(Player who, int x, int y, int z) {
        BlockBreakEvent event = new BlockBreakEvent(block(x, y, z), who);
        listener.onBreak(event);
        if (!event.isCancelled()) {
            listener.onBroken(event);
            blocks.remove(new Pos(x, y, z));
        }
        return event;
    }

    private PlayerInteractEvent rightClick(Player who, ItemStack hand, int x, int y, int z) {
        PlayerInteractEvent event = new PlayerInteractEvent(who, Action.RIGHT_CLICK_BLOCK, hand,
                block(x, y, z), BlockFace.UP);
        listener.onInteract(event);
        return event;
    }

    private void putGem(int x, int y, int z) {
        assertFalse(place(player("perm.gem"), custom(Material.AMETHYST_BLOCK, "gem"), x, y, z).isCancelled());
        assertNotNull(recorded(x, y, z));
    }

    // -------------------------------------------------------------------------------------------
    // place, break and use
    // -------------------------------------------------------------------------------------------

    @Test
    @DisplayName("placing needs the rule's permission; a permitted placement records the block")
    void placeGate() {
        BlockPlaceEvent refused = place(player(), custom(Material.AMETHYST_BLOCK, "gem"), 0, 64, 0);
        assertTrue(refused.isCancelled());
        assertEquals(1, told.size());
        assertNull(recorded(0, 64, 0));

        place(player("perm.gem"), custom(Material.AMETHYST_BLOCK, "gem"), 0, 64, 0);
        assertEquals(new Entry("minecraft:amethyst_block", List.of("gem")), recorded(0, 64, 0));

        assertFalse(place(player(CustomItemReader.BYPASS_PERMISSION), custom(Material.LANTERN, "lamp"),
                1, 64, 0).isCancelled(), "the bypass permission waives the gate");
        assertEquals(List.of("lamp"), recorded(1, 64, 0).rules(), "a bypassed placement is recorded");

        assertFalse(place(player(), plain(Material.STONE), 2, 64, 0).isCancelled());
        assertNull(recorded(2, 64, 0), "a plain block is not recorded");
    }

    @Test
    @DisplayName("a placement records every matched rule, even one that does not restrict placing")
    void recordsUnrestrictingRules() {
        gates = new CustomGates(true, List.of(rule("gem", "gem", Restriction.USE)));
        assertFalse(place(player(), custom(Material.AMETHYST_BLOCK, "gem"), 0, 64, 0).isCancelled());
        assertEquals(List.of("gem"), recorded(0, 64, 0).rules());
    }

    @Test
    @DisplayName("a placement over a recorded block needs its break permission, and replaces its entry")
    void placementReplaces() {
        putGem(0, 64, 0);
        assertTrue(place(player(), plain(Material.STONE), 0, 64, 0).isCancelled());
        assertEquals("minecraft:amethyst_block", recorded(0, 64, 0).material());
        assertEquals(1, told.size());

        assertFalse(place(player("perm.gem"), plain(Material.STONE), 0, 64, 0).isCancelled());
        assertNull(recorded(0, 64, 0));

        gates = new CustomGates(true, List.of(rule("gem", "gem", Restriction.USE)));
        putGem(1, 64, 0);
        assertFalse(place(player(), plain(Material.STONE), 1, 64, 0).isCancelled(),
                "a rule that does not restrict breaking");
    }

    @Test
    @DisplayName("each part of a multi-block placement is recorded")
    void multiPlace() {
        blocks.put(new Pos(0, 64, 0), Material.RED_BED);
        blocks.put(new Pos(0, 64, 1), Material.RED_BED);
        BlockMultiPlaceEvent event = new BlockMultiPlaceEvent(
                List.of(state(block(0, 64, 0)), state(block(0, 64, 1))), block(0, 63, 0),
                custom(Material.RED_BED, "gem"), player("perm.gem"), true, EquipmentSlot.HAND);
        listener.onPlace(event);
        listener.onPlaced(event);
        assertEquals("minecraft:red_bed", recorded(0, 64, 0).material());
        assertNotNull(recorded(0, 64, 1));
    }

    @Test
    @DisplayName("a bed or door placed over a recorded block with its other part needs the break permission")
    void multiPlaceOverRecorded() {
        place(player("perm.gem"), custom(Material.SNOW, "gem"), 0, 64, 1);
        blocks.put(new Pos(0, 64, 0), Material.RED_BED);
        blocks.put(new Pos(0, 64, 1), Material.RED_BED);
        BlockMultiPlaceEvent event = new BlockMultiPlaceEvent(
                List.of(state(block(0, 64, 0), Material.AIR), state(block(0, 64, 1), Material.SNOW)),
                block(0, 63, 0), plain(Material.RED_BED), player(), true, EquipmentSlot.HAND);
        listener.onPlace(event);
        assertTrue(event.isCancelled());
        assertEquals("minecraft:snow", recorded(0, 64, 1).material());
    }

    @Test
    @DisplayName("breaking a recorded block needs the permission, and a break clears its entry")
    void breakGate() {
        putGem(0, 64, 0);
        assertTrue(breakBlock(player(), 0, 64, 0).isCancelled());
        assertNotNull(recorded(0, 64, 0), "a refused break keeps the entry");

        assertFalse(breakBlock(player("perm.gem"), 0, 64, 0).isCancelled());
        assertNull(recorded(0, 64, 0));
        blocks.put(new Pos(0, 64, 0), Material.AMETHYST_BLOCK);
        assertFalse(breakBlock(player(), 0, 64, 0).isCancelled(), "a vanilla block in its place");
    }

    @Test
    @DisplayName("using a recorded block needs the permission; the item in hand is left alone")
    void useGate() {
        blocks.put(new Pos(0, 64, 0), Material.BARREL);
        gates = new CustomGates(true, List.of(rule("gem", "gem", Restriction.USE)));
        place(player(), custom(Material.BARREL, "gem"), 0, 64, 0);

        PlayerInteractEvent refused = rightClick(player(), plain(Material.STONE), 0, 64, 0);
        assertEquals(Event.Result.DENY, refused.useInteractedBlock());
        assertEquals(Event.Result.DEFAULT, refused.useItemInHand(), "building against it still works");
        assertEquals(1, told.size(), "a barrel would have opened, so the player is told");

        assertEquals(Event.Result.ALLOW, rightClick(player("perm.gem"), plain(Material.STONE), 0, 64, 0)
                .useInteractedBlock());
        blocks.put(new Pos(1, 64, 0), Material.BARREL);
        assertEquals(Event.Result.ALLOW, rightClick(player(), plain(Material.STONE), 1, 64, 0)
                .useInteractedBlock(), "an unrecorded barrel");
    }

    @Test
    @DisplayName("a reload applies to placed blocks on the next check")
    void configChangeApplies() {
        gates = new CustomGates(true, List.of(rule("gem", "gem", Restriction.USE)));
        place(player(), custom(Material.AMETHYST_BLOCK, "gem"), 0, 64, 0);
        place(player(), custom(Material.AMETHYST_BLOCK, "gem"), 1, 64, 0);
        assertFalse(breakBlock(player(), 1, 64, 0).isCancelled(), "break not restricted yet");

        gates = new CustomGates(true, List.of(rule("gem", "gem", Restriction.USE, Restriction.BREAK)));
        assertTrue(breakBlock(player(), 0, 64, 0).isCancelled(), "break restricted after the reload");

        gates = new CustomGates(true, List.of(rule("lamp", "lamp")));
        assertFalse(breakBlock(player(), 0, 64, 0).isCancelled(), "an entry for a removed rule");
    }

    @Test
    @DisplayName("a disabled section restricts nothing")
    void disabledSection() {
        putGem(0, 64, 0);
        gates = new CustomGates(false, gates.rules());
        assertFalse(breakBlock(player(), 0, 64, 0).isCancelled());
    }

    @Test
    @DisplayName("a block of another material than recorded is stale: it restricts nothing and is cleared")
    void staleMaterial() {
        putGem(0, 64, 0);
        blocks.put(new Pos(0, 64, 0), Material.STONE);
        BlockBreakEvent event = new BlockBreakEvent(block(0, 64, 0), player());
        listener.onBreak(event);
        assertFalse(event.isCancelled());
        assertNull(recorded(0, 64, 0));
    }

    // -------------------------------------------------------------------------------------------
    // Pistons
    // -------------------------------------------------------------------------------------------

    @Test
    @DisplayName("a push carries entries with their blocks and clears what the line moved into")
    void pistonPush() {
        putGem(1, 64, 0);
        putGem(2, 64, 0);
        // A recorded block in front of the line is destroyed by the push.
        blocks.put(new Pos(3, 64, 0), Material.AMETHYST_BLOCK);
        listener.onPlaced(new BlockPlaceEvent(block(3, 64, 0), state(block(3, 64, 0)), block(3, 63, 0),
                custom(Material.AMETHYST_BLOCK, "lamp"), player(), true, EquipmentSlot.HAND));
        assertEquals(List.of("lamp"), recorded(3, 64, 0).rules());

        listener.onPistonExtend(new BlockPistonExtendEvent(block(0, 64, 0),
                List.of(block(1, 64, 0), block(2, 64, 0)), BlockFace.EAST));
        assertNull(recorded(1, 64, 0));
        assertEquals(List.of("gem"), recorded(2, 64, 0).rules());
        assertEquals(List.of("gem"), recorded(3, 64, 0).rules(), "the destroyed block's entry is gone");
    }

    @Test
    @DisplayName("a block the piston destroys loses its entry instead of passing it on")
    void pistonDestroys() {
        // A custom carpet in front of the head, a vanilla carpet of the same colour beyond it.
        blocks.put(new Pos(1, 64, 0), Material.WHITE_CARPET);
        listener.onPlaced(new BlockPlaceEvent(block(1, 64, 0), state(block(1, 64, 0)), block(1, 63, 0),
                custom(Material.WHITE_CARPET, "gem"), player(), true, EquipmentSlot.HAND));
        blocks.put(new Pos(2, 64, 0), Material.WHITE_CARPET);
        listener.onPistonExtend(new BlockPistonExtendEvent(block(0, 64, 0), List.of(block(1, 64, 0)),
                BlockFace.EAST));
        assertNull(recorded(1, 64, 0));
        assertNull(recorded(2, 64, 0), "the vanilla carpet beyond is not restricted");

        // Pushed and destroyed together: the stone moves on, the carpet in its way is dropped.
        putGem(5, 64, 0);
        blocks.put(new Pos(6, 64, 0), Material.WHITE_CARPET);
        listener.onPlaced(new BlockPlaceEvent(block(6, 64, 0), state(block(6, 64, 0)), block(6, 63, 0),
                custom(Material.WHITE_CARPET, "lamp"), player(), true, EquipmentSlot.HAND));
        listener.onPistonExtend(new BlockPistonExtendEvent(block(4, 64, 0),
                List.of(block(5, 64, 0), block(6, 64, 0)), BlockFace.EAST));
        assertNull(recorded(5, 64, 0));
        assertEquals(List.of("gem"), recorded(6, 64, 0).rules());
        assertNull(recorded(7, 64, 0));
    }

    @Test
    @DisplayName("a pull carries the entry back toward the piston")
    void pistonPull() {
        putGem(2, 64, 0);
        listener.onPistonRetract(new BlockPistonRetractEvent(block(0, 64, 0), List.of(block(2, 64, 0)),
                BlockFace.WEST));
        assertNull(recorded(2, 64, 0));
        assertNotNull(recorded(1, 64, 0));
    }

    @Test
    @DisplayName("a push across a chunk border moves the entry into the next chunk")
    void pistonAcrossChunks() {
        putGem(15, 64, 0);
        listener.onPistonExtend(new BlockPistonExtendEvent(block(14, 64, 0), List.of(block(15, 64, 0)),
                BlockFace.EAST));
        assertNull(recorded(15, 64, 0));
        assertNotNull(recorded(16, 64, 0));
    }

    @Test
    @DisplayName("an empty push destroys the replaceable block in front of the head")
    void pistonEmptyPush() {
        putGem(1, 64, 0);
        listener.onPistonExtend(new BlockPistonExtendEvent(block(0, 64, 0), List.of(), BlockFace.EAST));
        assertNull(recorded(1, 64, 0));
    }

    // -------------------------------------------------------------------------------------------
    // Every other route that removes a block
    // -------------------------------------------------------------------------------------------

    @Test
    @DisplayName("a physics destroy clears the entry")
    void destroyed() {
        putGem(0, 64, 0);
        listener.onDestroyed(new BlockDestroyEvent(block(0, 64, 0), data(Material.AIR), data(Material.AIR), 0, true));
        assertNull(recorded(0, 64, 0));
    }

    @Test
    @DisplayName("an explosion that destroys its blocks clears them; one that keeps them does not")
    void explosions() {
        putGem(0, 64, 0);
        putGem(1, 64, 0);
        listener.onEntityExplode(new EntityExplodeEvent(ENTITY, new Location(world, 0, 64, 0),
                new ArrayList<>(List.of(block(0, 64, 0))), 1, ExplosionResult.KEEP));
        assertNotNull(recorded(0, 64, 0));
        listener.onEntityExplode(new EntityExplodeEvent(ENTITY, new Location(world, 0, 64, 0),
                new ArrayList<>(List.of(block(0, 64, 0))), 1, ExplosionResult.DESTROY));
        assertNull(recorded(0, 64, 0));

        listener.onBlockExplode(new BlockExplodeEvent(block(5, 64, 5), state(block(5, 64, 5)),
                new ArrayList<>(List.of(block(1, 64, 0))), 1, ExplosionResult.DESTROY_WITH_DECAY));
        assertNull(recorded(1, 64, 0));
    }

    @Test
    @DisplayName("burning, leaf decay and priming TNT clear the entry")
    void burnDecayPrime() {
        putGem(0, 64, 0);
        putGem(1, 64, 0);
        putGem(2, 64, 0);
        listener.onBurn(new BlockBurnEvent(block(0, 64, 0), null));
        listener.onDecay(new LeavesDecayEvent(block(1, 64, 0)));
        listener.onPrime(new TNTPrimeEvent(block(2, 64, 0), TNTPrimeEvent.PrimeCause.FIRE, null, null));
        assertNull(recorded(0, 64, 0));
        assertNull(recorded(1, 64, 0));
        assertNull(recorded(2, 64, 0));
    }

    @Test
    @DisplayName("an entity changing the block's material clears it; one keeping the material does not")
    void entityChange() {
        putGem(0, 64, 0);
        listener.onEntityChange(new EntityChangeBlockEvent(ENTITY, block(0, 64, 0),
                data(Material.AMETHYST_BLOCK)));
        assertNotNull(recorded(0, 64, 0));
        listener.onEntityChange(new EntityChangeBlockEvent(ENTITY, block(0, 64, 0), data(Material.AIR)));
        assertNull(recorded(0, 64, 0));
    }

    @Test
    @DisplayName("a player's tool changing a recorded block needs the use permission and keeps the entry")
    void toolChange() {
        putGem(0, 64, 0);
        EntityChangeBlockEvent refused = new EntityChangeBlockEvent(player(), block(0, 64, 0),
                data(Material.BUDDING_AMETHYST));
        listener.onChange(refused);
        assertTrue(refused.isCancelled());
        assertEquals(1, told.size());

        EntityChangeBlockEvent allowed = new EntityChangeBlockEvent(player("perm.gem"), block(0, 64, 0),
                data(Material.BUDDING_AMETHYST));
        listener.onChange(allowed);
        assertFalse(allowed.isCancelled());
        listener.onEntityChange(allowed);
        blocks.put(new Pos(0, 64, 0), Material.BUDDING_AMETHYST);
        assertEquals(new Entry("minecraft:budding_amethyst", List.of("gem")), recorded(0, 64, 0));
        assertTrue(breakBlock(player(), 0, 64, 0).isCancelled(), "the changed block is still gated");

        EntityChangeBlockEvent unrecorded = new EntityChangeBlockEvent(player(), block(5, 64, 0),
                data(Material.STONE));
        listener.onChange(unrecorded);
        assertFalse(unrecorded.isCancelled());
        listener.onEntityChange(new EntityChangeBlockEvent(player("perm.gem"), block(0, 64, 0),
                data(Material.AIR)));
        assertNull(recorded(0, 64, 0), "a player removing the block clears it");
    }

    @Test
    @DisplayName("a recorded block that fades is forgotten, so what forms in its place is vanilla")
    void fade() {
        place(player("perm.gem"), custom(Material.ICE, "gem"), 0, 64, 0);
        assertNotNull(recorded(0, 64, 0));
        listener.onFade(new BlockFadeEvent(block(0, 64, 0), state(block(0, 64, 0))));
        assertNull(recorded(0, 64, 0));
    }

    @Test
    @DisplayName("fluid flowing into a recorded block clears it; a dragon egg's teleport carries it")
    void flows() {
        putGem(1, 64, 0);
        blocks.put(new Pos(0, 64, 0), Material.WATER);
        listener.onFlow(new BlockFromToEvent(block(0, 64, 0), block(1, 64, 0)));
        assertNull(recorded(1, 64, 0));

        blocks.put(new Pos(4, 64, 0), Material.DRAGON_EGG);
        listener.onPlaced(new BlockPlaceEvent(block(4, 64, 0), state(block(4, 64, 0)), block(4, 63, 0),
                custom(Material.DRAGON_EGG, "gem"), player(), true, EquipmentSlot.HAND));
        listener.onFlow(new BlockFromToEvent(block(4, 64, 0), block(9, 66, 2)));
        assertNull(recorded(4, 64, 0));
        assertEquals("minecraft:dragon_egg", recorded(9, 66, 2).material());
    }

    // -------------------------------------------------------------------------------------------
    // Persistence and regions
    // -------------------------------------------------------------------------------------------

    @Test
    @DisplayName("entries survive a chunk unload and reload, and a restart")
    void persistence() {
        putGem(0, 64, 0);
        putGem(-17, -40, 33);
        restart();
        assertEquals(List.of("gem"), recorded(0, 64, 0).rules());
        assertEquals(List.of("gem"), recorded(-17, -40, 33).rules());
        assertTrue(breakBlock(player(), 0, 64, 0).isCancelled(), "still gated after the restart");

        breakBlock(player("perm.gem"), 0, 64, 0);
        assertTrue(saved.get(chunk(0, 0)).isEmpty(), "an emptied chunk carries no record");
    }

    @Test
    @DisplayName("a write for a chunk another region owns runs on that region")
    void foreignChunk() {
        putGem(16, 64, 0);
        foreign.add(chunk(1, 0));
        assertNull(recorded(16, 64, 0), "a foreign chunk reads as nothing recorded");
        listener.onBlockExplode(new BlockExplodeEvent(block(15, 64, 0), state(block(15, 64, 0)),
                new ArrayList<>(List.of(block(16, 64, 0))), 1, ExplosionResult.DESTROY));
        assertEquals(1, scheduled.size());
        foreign.clear();
        assertNotNull(recorded(16, 64, 0), "not cleared off its region");
        scheduled.forEach(Runnable::run);
        assertNull(recorded(16, 64, 0));
    }

    // -------------------------------------------------------------------------------------------
    // Event contract
    // -------------------------------------------------------------------------------------------

    @Test
    @DisplayName("every handler skips cancelled events")
    void handlersIgnoreCancelled() {
        int handlers = 0;
        for (Method method : CustomBlockListener.class.getDeclaredMethods()) {
            EventHandler handler = method.getAnnotation(EventHandler.class);
            if (handler != null) {
                handlers++;
                assertTrue(handler.ignoreCancelled(), method.getName());
            }
        }
        assertEquals(17, handlers);
    }
}
