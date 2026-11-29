package com.ninja6.antispeedrun.listeners;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;
import java.util.function.Supplier;

import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockState;
import org.bukkit.block.PistonMoveReaction;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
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
import org.bukkit.inventory.ItemStack;
import org.bukkit.permissions.Permissible;

import com.destroystokyo.paper.event.block.BlockDestroyEvent;
import com.ninja6.antispeedrun.config.CustomGates;
import com.ninja6.antispeedrun.config.CustomGates.Restriction;
import com.ninja6.antispeedrun.config.CustomGates.Rule;
import com.ninja6.antispeedrun.gating.CustomItemReader;
import com.ninja6.antispeedrun.storage.CustomBlockLedger.Entry;
import com.ninja6.antispeedrun.storage.CustomBlockRegistry;
import com.ninja6.antispeedrun.storage.PlacedBlockLedger.Position;
import com.ninja6.antispeedrun.storage.PlacedBlockRegistry;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;

/**
 * Gates placing, breaking and using blocks placed from a custom item (#311), and keeps the
 * {@link CustomBlockRegistry} in step with the world.
 *
 * <h2>What is checked against what</h2>
 *
 * <p>{@code place} is checked against the item in hand, through {@link CustomItemReader}.
 * {@code break} and {@code use} are checked against the record, because the placed block no longer
 * carries the item's identity. A right-click on a recorded block counts as using it: it is denied
 * the block's own interaction, while the item in hand keeps working, so a player can still build
 * against the block.
 *
 * <p>A placement is recorded with every rule its item matches, whatever those rules restrict and
 * whether or not the player bypasses them. The rules are looked up by id on each check, so a reload
 * that adds {@code break} to a rule applies to blocks already placed, and an entry whose rule was
 * removed, or whose section is disabled, restricts nothing.
 *
 * <h2>Keeping the record honest</h2>
 *
 * <p>A stale entry would restrict a vanilla block, so every route that removes a block clears its
 * entry: a player break, a physics destroy ({@code BlockDestroyEvent}, which covers lost support and
 * the other half of a door or bed), explosions that destroy what they list, burning, fluid flowing
 * into the block, entity changes (falling blocks, endermen, withers, silverfish), fading (melting
 * ice and snow, dying coral), leaf decay and TNT priming. A placement over a recorded block replaces its entry, and needs the {@code break}
 * permission for it. A player's tool turning a recorded block into another (waxing, stripping,
 * tilling) needs the {@code use} permission and keeps the entry on the new material. Pistons carry entries with their
 * blocks, and a dragon egg's teleport carries its entry.
 *
 * <p>Each entry also holds the material its block had when recorded. A block found with any other
 * material was replaced by a route nothing here saw (a form, a spread, a command), so the
 * entry is ignored and cleared on that check.
 *
 * <h2>Events</h2>
 *
 * <p>Gates run at {@code HIGH} and record-keeping at {@code MONITOR}, and every handler skips
 * cancelled events: a protection plugin's cancellation stands, and holding a rule's permission never
 * grants building or breaking rights. Each event fires on the region that owns its blocks.
 * Restoring a custom item's identity onto its drops is the custom-content plugin's job, not this
 * one's.
 */
public final class CustomBlockListener implements Listener {

    private final CustomBlockRegistry registry;
    private final Supplier<CustomGates> gates;
    private final Predicate<Material> interactable;

    /**
     * @param gates the live section, read on every check; production passes
     *              {@code () -> plugin.configuration().customGates()}
     */
    public CustomBlockListener(CustomBlockRegistry registry, Supplier<CustomGates> gates) {
        this(registry, gates, CustomBlockListener::interactable);
    }

    /** As the public constructor, judging interactable blocks with {@code interactable}. */
    CustomBlockListener(CustomBlockRegistry registry, Supplier<CustomGates> gates,
            Predicate<Material> interactable) {
        this.registry = Objects.requireNonNull(registry, "registry");
        this.gates = Objects.requireNonNull(gates, "gates");
        this.interactable = Objects.requireNonNull(interactable, "interactable");
    }

    // -------------------------------------------------------------------------------------------
    // Gates
    // -------------------------------------------------------------------------------------------

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent event) {
        List<Rule> rules = matches(event.getItemInHand());
        if (refuse(event.getPlayer(), rules, Restriction.PLACE)
                || refuse(event.getPlayer(), replacedRules(event), Restriction.BREAK)) {
            event.setCancelled(true);
        }
    }

    /**
     * The live rules of every recorded block the placement replaces, such as a custom snow layer or
     * vine, including those under the other parts of a bed or door. The world already holds the
     * placed blocks, so each entry is checked against its replaced state's material rather than
     * through {@link #rulesAt}.
     */
    private List<Rule> replacedRules(BlockPlaceEvent event) {
        List<BlockState> replaced = event instanceof BlockMultiPlaceEvent multi
                ? multi.getReplacedBlockStates() : List.of(event.getBlockReplacedState());
        List<Rule> rules = new ArrayList<>();
        for (BlockState state : replaced) {
            Entry entry = registry.get(state.getBlock());
            if (entry != null && entry.material().equals(materialKey(state.getType()))) {
                rules.addAll(resolve(entry, gates.get()));
            }
        }
        return rules;
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent event) {
        if (refuse(event.getPlayer(), rulesAt(event.getBlock()), Restriction.BREAK)) {
            event.setCancelled(true);
        }
    }

    /** A right-click on a recorded block. The item in hand is left alone. */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onInteract(PlayerInteractEvent event) {
        Block clicked = event.getClickedBlock();
        if (event.getAction() != Action.RIGHT_CLICK_BLOCK || clicked == null
                || event.useInteractedBlock() == Event.Result.DENY) {
            return;
        }
        List<Rule> rules = rulesAt(clicked);
        if (rules.isEmpty()) {
            return;
        }
        if (refused(event.getPlayer(), rules, Restriction.USE)) {
            event.setUseInteractedBlock(Event.Result.DENY);
            if (interactable.test(clicked.getType())) {
                // Only for a block a right-click would have done something with; building against
                // a plain custom block is not a refusal worth a message.
                tell(event.getPlayer(), Restriction.USE);
            }
        }
    }

    /**
     * A player changing a recorded block's material with the item in hand: waxing or scraping
     * copper, stripping a log, tilling, flattening a path. The item use is not covered by
     * {@link #onInteract}, so the change is gated here as using the block. A permitted change keeps
     * the entry on the new material (see {@link #onEntityChange}), so the block stays gated.
     */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onChange(EntityChangeBlockEvent event) {
        if (event.getEntity() instanceof Player player && event.getTo() != event.getBlock().getType()
                && refuse(player, rulesAt(event.getBlock()), Restriction.USE)) {
            event.setCancelled(true);
        }
    }

    /** Whether a right-click on {@code material} does something of its own, as Bukkit judges it. */
    @SuppressWarnings("deprecation")
    static boolean interactable(Material material) {
        return material.isInteractable();
    }

    /**
     * The live rules recorded for {@code block}; empty when none is recorded, the section is
     * disabled, or the entry is stale, which is cleared here.
     */
    List<Rule> rulesAt(Block block) {
        Entry entry = registry.get(block);
        if (entry == null) {
            return List.of();
        }
        if (!entry.material().equals(materialKey(block.getType()))) {
            registry.clear(block);
            return List.of();
        }
        return resolve(entry, gates.get());
    }

    /** The rules {@code entry} names that {@code section} still declares, in entry order. */
    static List<Rule> resolve(Entry entry, CustomGates section) {
        if (!section.enabled()) {
            return List.of();
        }
        List<Rule> found = new ArrayList<>(entry.rules().size());
        for (String id : entry.rules()) {
            for (Rule rule : section.rules()) {
                if (rule.id().equals(id)) {
                    found.add(rule);
                    break;
                }
            }
        }
        return found;
    }

    /** Every rule {@code item} matches under the live section. */
    private List<Rule> matches(ItemStack item) {
        CustomItemReader reader = CustomItemReader.forGates(gates.get());
        return reader.isEmpty() ? List.of() : reader.matches(item);
    }

    /**
     * Whether {@code who} is refused {@code action} under {@code rules}: some rule that restricts it
     * names a permission they lack, and they do not hold the bypass. No permission is read when no
     * rule restricts the action.
     */
    static boolean refused(Permissible who, List<Rule> rules, Restriction action) {
        return !rules.isEmpty()
                && CustomItemReader.missingPermission(rules, action, who::hasPermission) != null
                && !CustomItemReader.bypassed(who);
    }

    private static boolean refuse(Player player, List<Rule> rules, Restriction action) {
        if (!refused(player, rules, action)) {
            return false;
        }
        tell(player, action);
        return true;
    }

    private static void tell(Player player, Restriction action) {
        player.sendActionBar(Component.text("You do not have permission to " + action.configName()
                + " this block.", NamedTextColor.RED));
    }

    // -------------------------------------------------------------------------------------------
    // Recording
    // -------------------------------------------------------------------------------------------

    /**
     * A placement that happened. Every position it filled loses any old entry, and gains one when the
     * item matched a rule. A {@code BlockMultiPlaceEvent} (a bed, a door) records each part. The
     * world already holds the placed blocks at {@code MONITOR}, so each is recorded with the
     * material now there.
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlaced(BlockPlaceEvent event) {
        List<Block> placed = new ArrayList<>();
        if (event instanceof BlockMultiPlaceEvent multi) {
            for (BlockState replaced : multi.getReplacedBlockStates()) {
                placed.add(replaced.getBlock());
            }
        } else {
            placed.add(event.getBlockPlaced());
        }
        List<Rule> rules = matches(event.getItemInHand());
        List<Position> positions = new ArrayList<>(placed.size());
        Map<Position, Entry> added = new LinkedHashMap<>();
        for (Block block : placed) {
            Position at = PlacedBlockRegistry.position(block);
            positions.add(at);
            if (!rules.isEmpty()) {
                added.put(at, entry(block.getType(), rules));
            }
        }
        registry.update(event.getBlock().getWorld(), positions, added);
    }

    /** The entry for a block of {@code material} placed from an item matching {@code rules}. */
    static Entry entry(Material material, List<Rule> rules) {
        List<String> ids = new ArrayList<>(rules.size());
        for (Rule rule : rules) {
            ids.add(rule.id());
        }
        return new Entry(materialKey(material), ids);
    }

    static String materialKey(Material material) {
        return material.getKey().asString();
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBroken(BlockBreakEvent event) {
        registry.clear(event.getBlock());
    }

    /** Lost support, the second half of a door or bed, and the other physics removals Paper reports. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDestroyed(BlockDestroyEvent event) {
        registry.clear(event.getBlock());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityExplode(EntityExplodeEvent event) {
        if (PlacedBlockListener.destroysBlocks(event.getExplosionResult())) {
            clearAll(event.getLocation().getWorld(), event.blockList());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockExplode(BlockExplodeEvent event) {
        if (PlacedBlockListener.destroysBlocks(event.getExplosionResult())) {
            clearAll(event.getBlock().getWorld(), event.blockList());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBurn(BlockBurnEvent event) {
        registry.clear(event.getBlock());
    }

    /**
     * A fluid spreading, or a dragon egg teleporting. A fluid only destroys what it flows into when
     * that is neither air nor fluid already, which keeps the record out of almost every flow event.
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onFlow(BlockFromToEvent event) {
        Block from = event.getBlock();
        Block to = event.getToBlock();
        if (from.getType() == Material.DRAGON_EGG) {
            Entry entry = registry.get(from);
            Position source = PlacedBlockRegistry.position(from);
            Position destination = PlacedBlockRegistry.position(to);
            registry.update(from.getWorld(), List.of(source, destination),
                    entry == null ? Map.of() : Map.of(destination, entry));
            return;
        }
        if (!to.isEmpty() && !to.isLiquid()) {
            registry.clear(to);
        }
    }

    /**
     * An entity turning the block into another material: a block starting to fall, an enderman
     * taking it, a wither or silverfish breaking it, a falling block landing. A change that keeps
     * the material, such as redstone ore lighting up, keeps the entry. A player turning the block
     * into another block with a tool keeps the entry too, moved onto the new material.
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityChange(EntityChangeBlockEvent event) {
        Block block = event.getBlock();
        Material to = event.getTo();
        if (to == block.getType()) {
            return;
        }
        if (event.getEntity() instanceof Player && to != Material.AIR && to != Material.CAVE_AIR
                && to != Material.VOID_AIR) {
            Entry entry = registry.get(block);
            if (entry != null && entry.material().equals(materialKey(block.getType()))) {
                Position at = PlacedBlockRegistry.position(block);
                registry.update(block.getWorld(), List.of(at),
                        Map.of(at, new Entry(materialKey(to), entry.rules())));
                return;
            }
        }
        registry.clear(block);
    }

    /**
     * Ice melting, snow melting, coral dying. Without this, a custom ice block that melts and
     * freezes again would leave its entry matching the new vanilla ice.
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onFade(BlockFadeEvent event) {
        registry.clear(event.getBlock());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDecay(LeavesDecayEvent event) {
        registry.clear(event.getBlock());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPrime(TNTPrimeEvent event) {
        registry.clear(event.getBlock());
    }

    /**
     * A piston pushing. With nothing listed, its head still destroys a replaceable block in front,
     * so that position is cleared.
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPistonExtend(BlockPistonExtendEvent event) {
        if (event.getBlocks().isEmpty()) {
            registry.clear(event.getBlock().getRelative(event.getDirection()));
        } else {
            piston(event.getBlock().getWorld(), event.getBlocks(), event.getDirection());
        }
    }

    /**
     * A sticky piston pulling. Bukkit reports the direction the blocks travel, as for an extension.
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPistonRetract(BlockPistonRetractEvent event) {
        if (!event.getBlocks().isEmpty()) {
            piston(event.getBlock().getWorld(), event.getBlocks(), event.getDirection());
        }
    }

    /**
     * A piston event's blocks hold both what it moves and what it destroys (the server appends its
     * destroy list to its push list). A block whose move reaction is {@code BREAK} is destroyed,
     * so its entry is dropped rather than carried onto whatever lies beyond it.
     */
    private void piston(World world, List<Block> listed, BlockFace direction) {
        List<Block> moved = new ArrayList<>(listed.size());
        List<Block> destroyed = new ArrayList<>();
        for (Block block : listed) {
            (block.getPistonMoveReaction() == PistonMoveReaction.BREAK ? destroyed : moved).add(block);
        }
        registry.move(world, moved, destroyed, direction);
    }

    private void clearAll(World world, List<Block> blocks) {
        if (world != null) {
            registry.clear(world, blocks);
        }
    }
}
