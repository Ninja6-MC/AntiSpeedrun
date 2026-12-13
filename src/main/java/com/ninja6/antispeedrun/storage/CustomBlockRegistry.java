package com.ninja6.antispeedrun.storage;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;

import com.ninja6.antispeedrun.storage.CustomBlockLedger.Cells;
import com.ninja6.antispeedrun.storage.CustomBlockLedger.Entry;
import com.ninja6.antispeedrun.storage.PlacedBlockLedger.Position;

/**
 * Which placed blocks came from a custom item, and under which {@code custom-gates} rules (#311).
 *
 * <p>Separate from {@link PlacedBlockRegistry}: that record withholds mining credit and only ever
 * holds credit-relevant materials, while this one restricts breaking and using a block and holds
 * whatever material a custom item placed. The record is two keys in each chunk's
 * {@code PersistentDataContainer}: {@code antispeedrun:custom-blocks}, an {@code INTEGER_ARRAY} of
 * cells in {@link PlacedBlockLedger}'s encoding, and {@code antispeedrun:custom-block-rules}, a
 * list of strings with one {@link Entry} per cell. {@link CustomBlockLedger} owns the encoding. A
 * chunk with nothing recorded carries neither key. The chunk saves both with itself, so the record
 * survives an unload and a restart with nothing to load.
 *
 * <h2>Threading</h2>
 *
 * The region-ownership contract of {@link PlacedBlockRegistry}. Call these from an event for a block
 * in the current region. A write for a chunk another region owns goes to that chunk's
 * {@code RegionScheduler}. A read for such a chunk answers nothing recorded: this record restricts,
 * so not knowing errs toward restricting nothing.
 */
public final class CustomBlockRegistry {

    private final Plugin plugin;
    private final CustomBlockLedger<World> ledger;

    public CustomBlockRegistry(Plugin plugin) {
        this.plugin = Objects.requireNonNull(plugin, "plugin");
        this.ledger = new CustomBlockLedger<>(new PdcChunks(
                new NamespacedKey(plugin, "custom-blocks"), new NamespacedKey(plugin, "custom-block-rules")));
    }

    /** The entry for {@code block}, or null when none is recorded or another region owns its chunk. */
    public Entry get(Block block) {
        World world = block.getWorld();
        if (!owned(world, block.getX() >> 4, block.getZ() >> 4)) {
            return null;
        }
        return ledger.get(world, PlacedBlockRegistry.position(block));
    }

    /** Clears {@code removed}, then records {@code added}; see {@link CustomBlockLedger#update}. */
    public void update(World world, Collection<Position> removed, Map<Position, Entry> added) {
        Objects.requireNonNull(world, "world");
        Map<Long, List<Position>> foreignRemoved = new LinkedHashMap<>();
        Map<Long, Map<Position, Entry>> foreignAdded = new LinkedHashMap<>();
        List<Position> localRemoved = new ArrayList<>(removed.size());
        for (Position at : removed) {
            if (owned(world, at)) {
                localRemoved.add(at);
            } else {
                foreignRemoved.computeIfAbsent(chunkKey(at), k -> new ArrayList<>()).add(at);
            }
        }
        Map<Position, Entry> localAdded = new LinkedHashMap<>();
        for (Map.Entry<Position, Entry> add : added.entrySet()) {
            if (owned(world, add.getKey())) {
                localAdded.put(add.getKey(), add.getValue());
            } else {
                foreignAdded.computeIfAbsent(chunkKey(add.getKey()), k -> new LinkedHashMap<>())
                        .put(add.getKey(), add.getValue());
            }
        }
        if (!localRemoved.isEmpty() || !localAdded.isEmpty()) {
            ledger.update(world, localRemoved, localAdded);
        }

        Set<Long> foreign = new LinkedHashSet<>(foreignRemoved.keySet());
        foreign.addAll(foreignAdded.keySet());
        for (long chunk : foreign) {
            List<Position> chunkRemoved = foreignRemoved.getOrDefault(chunk, List.of());
            Map<Position, Entry> chunkAdded = foreignAdded.getOrDefault(chunk, Map.of());
            plugin.getServer().getRegionScheduler().execute(plugin, world,
                    (int) (chunk >> 32), (int) chunk,
                    () -> ledger.update(world, chunkRemoved, chunkAdded));
        }
    }

    /** Forgets each of {@code blocks}. */
    public void clear(World world, Collection<Block> blocks) {
        if (blocks.isEmpty()) {
            return;
        }
        List<Position> positions = new ArrayList<>(blocks.size());
        for (Block block : blocks) {
            positions.add(PlacedBlockRegistry.position(block));
        }
        update(world, positions, Map.of());
    }

    /** Forgets {@code block}. */
    public void clear(Block block) {
        update(block.getWorld(), List.of(PlacedBlockRegistry.position(block)), Map.of());
    }

    /**
     * Records a piston moving {@code moved} one block along {@code direction} and destroying
     * {@code destroyed}: each moved block's entry goes with it, and every source, destination and
     * destroyed block is cleared first. A destroyed block's entry is dropped, never carried.
     *
     * <p>A piston's blocks always lie in chunks its own region owns. Were one not to, its entry could
     * not be read here; the move would clear it and carry nothing, which leaves the block
     * unrestricted rather than restricting a block that did not come from a custom item.
     */
    public void move(World world, List<Block> moved, List<Block> destroyed, BlockFace direction) {
        Objects.requireNonNull(world, "world");
        int dx = direction.getModX();
        int dy = direction.getModY();
        int dz = direction.getModZ();
        List<Position> sources = new ArrayList<>(moved.size());
        List<Position> readable = new ArrayList<>(moved.size());
        for (Block block : moved) {
            Position at = PlacedBlockRegistry.position(block);
            sources.add(at);
            if (owned(world, at)) {
                readable.add(at);
            }
        }
        Map<Position, Entry> carried = new LinkedHashMap<>();
        for (Map.Entry<Position, Entry> entry : ledger.get(world, readable).entrySet()) {
            carried.put(entry.getKey().offset(dx, dy, dz), entry.getValue());
        }
        List<Position> cleared = new ArrayList<>(sources);
        cleared.addAll(PlacedBlockLedger.destinations(sources, dx, dy, dz));
        for (Block block : destroyed) {
            cleared.add(PlacedBlockRegistry.position(block));
        }
        update(world, cleared, carried);
    }

    private boolean owned(World world, Position at) {
        return owned(world, at.x() >> 4, at.z() >> 4);
    }

    private boolean owned(World world, int chunkX, int chunkZ) {
        return plugin.getServer().isOwnedByCurrentRegion(world, chunkX, chunkZ);
    }

    private static long chunkKey(Position at) {
        return ((long) (at.x() >> 4) << 32) | ((at.z() >> 4) & 0xFFFFFFFFL);
    }

    /** The chunk PDC behind the ledger. Only ever called for a chunk the thread owns. */
    record PdcChunks(NamespacedKey cellsKey, NamespacedKey entriesKey)
            implements CustomBlockLedger.ChunkAccess<World> {

        @Override
        public Cells read(World world, int chunkX, int chunkZ) {
            PersistentDataContainer container = container(world, chunkX, chunkZ);
            int[] cells = container.get(cellsKey, PersistentDataType.INTEGER_ARRAY);
            if (cells == null) {
                return null;
            }
            List<String> entries = container.get(entriesKey, PersistentDataType.LIST.strings());
            return new Cells(cells, entries == null ? List.of() : entries);
        }

        @Override
        public void write(World world, int chunkX, int chunkZ, Cells cells) {
            PersistentDataContainer container = container(world, chunkX, chunkZ);
            if (cells.isEmpty()) {
                container.remove(cellsKey);
                container.remove(entriesKey);
            } else {
                container.set(cellsKey, PersistentDataType.INTEGER_ARRAY, cells.cells());
                container.set(entriesKey, PersistentDataType.LIST.strings(), cells.entries());
            }
        }

        private static PersistentDataContainer container(World world, int chunkX, int chunkZ) {
            return world.getChunkAt(chunkX, chunkZ).getPersistentDataContainer();
        }
    }
}
