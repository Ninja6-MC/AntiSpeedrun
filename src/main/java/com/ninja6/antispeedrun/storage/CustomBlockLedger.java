package com.ninja6.antispeedrun.storage;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import com.ninja6.antispeedrun.storage.PlacedBlockLedger.Position;

/**
 * The custom block record's bookkeeping, apart from Bukkit (#311).
 *
 * <p>Each chunk holds a sorted {@code int[]} of cells, packed as {@link PlacedBlockLedger} packs
 * them, and a parallel list with one {@link Entry} per cell: the material the block had when it was
 * recorded and the ids of the {@code custom-gates} rules its item matched. Like the placed-block
 * ledger, nothing is held in memory; every answer is read from the chunk.
 *
 * <p>A chunk whose two halves disagree in length, or whose cells are out of order, is read as
 * holding nothing, and a cell whose entry does not decode reads as nothing recorded. The record
 * exists to restrict blocks, so damage errs toward restricting nothing; the next write for that
 * chunk drops whatever is damaged.
 *
 * @param <W> the world handle; {@code org.bukkit.World} in production, anything in tests
 */
public final class CustomBlockLedger<W> {

    /** Reads and writes one chunk's record. The caller guarantees it owns that chunk. */
    public interface ChunkAccess<W> {

        /** The chunk's record, or {@code null} when it holds none. */
        Cells read(W world, int chunkX, int chunkZ);

        /** Replaces the chunk's record; an empty one removes it from the chunk. */
        void write(W world, int chunkX, int chunkZ, Cells cells);
    }

    /**
     * One chunk's record: sorted packed cells and the encoded {@link Entry} for each, by index.
     *
     * @param cells   ascending packed cells
     * @param entries one {@link Entry#encode encoded} entry per cell
     */
    public record Cells(int[] cells, List<String> entries) {

        static final Cells EMPTY = new Cells(new int[0], List.of());

        public Cells {
            Objects.requireNonNull(cells, "cells");
            entries = List.copyOf(entries);
        }

        /** Whether this record holds nothing. */
        public boolean isEmpty() {
            return cells.length == 0;
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Cells that && Arrays.equals(cells, that.cells)
                    && entries.equals(that.entries);
        }

        @Override
        public int hashCode() {
            return 31 * Arrays.hashCode(cells) + entries.hashCode();
        }

        @Override
        public String toString() {
            return "Cells" + Arrays.toString(cells) + entries;
        }
    }

    /**
     * What is recorded for one block.
     *
     * @param material the block's material key when it was recorded, {@code namespace:path}. A
     *                 block found with any other material has been replaced by a route no listener
     *                 saw, and its entry is stale
     * @param rules    the ids of the rules the placed item matched; never empty
     */
    public record Entry(String material, List<String> rules) {

        /**
         * Separates the fields of an encoded entry. A YAML document cannot contain a NUL, so no
         * rule id can either.
         */
        private static final char SEPARATOR = '\0';

        public Entry {
            Objects.requireNonNull(material, "material");
            rules = List.copyOf(rules);
            if (rules.isEmpty()) {
                throw new IllegalArgumentException("an entry names at least one rule");
            }
        }

        /** The stored form: the material, then each rule id, separated by NUL. */
        public String encode() {
            StringBuilder out = new StringBuilder(material);
            for (String rule : rules) {
                out.append(SEPARATOR).append(rule);
            }
            return out.toString();
        }

        /** The entry {@code encoded} holds, or null when it is not one. */
        public static Entry decode(String encoded) {
            if (encoded == null) {
                return null;
            }
            String[] parts = encoded.split(String.valueOf(SEPARATOR), -1);
            if (parts.length < 2 || parts[0].isEmpty()) {
                return null;
            }
            return new Entry(parts[0], Arrays.asList(parts).subList(1, parts.length));
        }
    }

    private final ChunkAccess<W> chunks;

    public CustomBlockLedger(ChunkAccess<W> chunks) {
        this.chunks = Objects.requireNonNull(chunks, "chunks");
    }

    /** The entry for the block at {@code at}, or null when none is recorded. */
    public Entry get(W world, Position at) {
        Cells cells = read(world, at.x() >> 4, at.z() >> 4);
        int index = Arrays.binarySearch(cells.cells(), PlacedBlockLedger.cell(at));
        return index < 0 ? null : Entry.decode(cells.entries().get(index));
    }

    /** The entries recorded at any of {@code positions}, reading each chunk once. */
    public Map<Position, Entry> get(W world, Collection<Position> positions) {
        Map<Long, Cells> read = new HashMap<>();
        Map<Position, Entry> found = new LinkedHashMap<>();
        for (Position at : positions) {
            Cells cells = read.computeIfAbsent(chunkKey(at), k -> read(world, at.x() >> 4, at.z() >> 4));
            int index = Arrays.binarySearch(cells.cells(), PlacedBlockLedger.cell(at));
            if (index >= 0) {
                Entry entry = Entry.decode(cells.entries().get(index));
                if (entry != null) {
                    found.put(at, entry);
                }
            }
        }
        return found;
    }

    /**
     * Clears {@code removed}, then records {@code added}, reading and writing each chunk at most once.
     * Removals come first, so a piston move whose destinations are other blocks' sources ends with
     * every destination recorded. A chunk that comes out unchanged is not written.
     */
    public void update(W world, Collection<Position> removed, Map<Position, Entry> added) {
        Objects.requireNonNull(removed, "removed");
        Objects.requireNonNull(added, "added");
        Map<Long, ChunkEdit> edits = new LinkedHashMap<>();
        for (Position at : removed) {
            edit(edits, at).removed.add(PlacedBlockLedger.cell(at));
        }
        for (Map.Entry<Position, Entry> add : added.entrySet()) {
            edit(edits, add.getKey()).added.put(PlacedBlockLedger.cell(add.getKey()), add.getValue().encode());
        }
        for (ChunkEdit edit : edits.values()) {
            Cells before = read(world, edit.chunkX, edit.chunkZ);
            Map<Integer, String> after = new HashMap<>();
            for (int i = 0; i < before.cells().length; i++) {
                String entry = before.entries().get(i);
                if (Entry.decode(entry) != null) {
                    after.put(before.cells()[i], entry);
                }
            }
            for (int cell : edit.removed) {
                after.remove(cell);
            }
            after.putAll(edit.added);
            Cells result = cells(after);
            if (!result.equals(before)) {
                chunks.write(world, edit.chunkX, edit.chunkZ, result);
            }
        }
    }

    /** The chunk's record, or {@link Cells#EMPTY} when it holds none or a damaged one. */
    private Cells read(W world, int chunkX, int chunkZ) {
        Cells cells = chunks.read(world, chunkX, chunkZ);
        if (cells == null || cells.cells().length != cells.entries().size()) {
            return Cells.EMPTY;
        }
        for (int i = 1; i < cells.cells().length; i++) {
            if (cells.cells()[i - 1] >= cells.cells()[i]) {
                return Cells.EMPTY;
            }
        }
        return cells;
    }

    private static Cells cells(Map<Integer, String> byCell) {
        int[] sorted = byCell.keySet().stream().mapToInt(Integer::intValue).sorted().toArray();
        List<String> entries = new ArrayList<>(sorted.length);
        for (int cell : sorted) {
            entries.add(byCell.get(cell));
        }
        return new Cells(sorted, entries);
    }

    private static long chunkKey(Position at) {
        return ((long) (at.x() >> 4) << 32) | ((at.z() >> 4) & 0xFFFFFFFFL);
    }

    private static ChunkEdit edit(Map<Long, ChunkEdit> edits, Position at) {
        return edits.computeIfAbsent(chunkKey(at), k -> new ChunkEdit(at.x() >> 4, at.z() >> 4));
    }

    /** One chunk's pending removals and additions. */
    private static final class ChunkEdit {

        final int chunkX;
        final int chunkZ;
        final List<Integer> removed = new ArrayList<>();
        final Map<Integer, String> added = new LinkedHashMap<>();

        ChunkEdit(int chunkX, int chunkZ) {
            this.chunkX = chunkX;
            this.chunkZ = chunkZ;
        }
    }
}
