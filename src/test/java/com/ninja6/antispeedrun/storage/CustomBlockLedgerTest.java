package com.ninja6.antispeedrun.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.ninja6.antispeedrun.storage.CustomBlockLedger.Cells;
import com.ninja6.antispeedrun.storage.CustomBlockLedger.Entry;
import com.ninja6.antispeedrun.storage.PlacedBlockLedger.Position;

/** The custom block record's encoding and bookkeeping (#311). */
class CustomBlockLedgerTest {

    /** Chunks as a map, and a log of every write, standing in for the chunk containers. */
    private static final class Chunks implements CustomBlockLedger.ChunkAccess<String> {
        final Map<String, Cells> saved = new HashMap<>();
        final List<String> writes = new ArrayList<>();

        @Override
        public Cells read(String world, int chunkX, int chunkZ) {
            return saved.get(world + chunkX + "," + chunkZ);
        }

        @Override
        public void write(String world, int chunkX, int chunkZ, Cells cells) {
            String key = world + chunkX + "," + chunkZ;
            writes.add(key);
            if (cells.isEmpty()) {
                saved.remove(key);
            } else {
                saved.put(key, cells);
            }
        }
    }

    private static final String W = "w";
    private static final Entry GEM = new Entry("minecraft:amethyst_block", List.of("gem"));
    private static final Entry LAMP = new Entry("minecraft:lantern", List.of("lamp", "light"));

    private final Chunks chunks = new Chunks();
    private final CustomBlockLedger<String> ledger = new CustomBlockLedger<>(chunks);

    private static Position at(int x, int y, int z) {
        return new Position(x, y, z);
    }

    @Test
    @DisplayName("an entry survives encoding, and anything that is not one decodes to null")
    void entryRoundTrip() {
        assertEquals(GEM, Entry.decode(GEM.encode()));
        assertEquals(LAMP, Entry.decode(LAMP.encode()));
        assertNull(Entry.decode(null));
        assertNull(Entry.decode("minecraft:stone"), "an entry names at least one rule");
        assertNull(Entry.decode("\0gem"), "an entry names its material");
        assertThrows(IllegalArgumentException.class, () -> new Entry("minecraft:stone", List.of()));
    }

    @Test
    @DisplayName("a recorded block reads back, other blocks read nothing, and clearing forgets it")
    void recordReadClear() {
        ledger.update(W, List.of(), Map.of(at(3, 64, -5), GEM, at(-20, -60, 40), LAMP));
        assertEquals(GEM, ledger.get(W, at(3, 64, -5)));
        assertEquals(LAMP, ledger.get(W, at(-20, -60, 40)));
        assertNull(ledger.get(W, at(3, 65, -5)));
        assertNull(ledger.get(W, at(19, 64, -5)), "the same cell in the next chunk");

        ledger.update(W, List.of(at(3, 64, -5)), Map.of());
        assertNull(ledger.get(W, at(3, 64, -5)));
        assertEquals(1, chunks.saved.size(), "a chunk left with nothing carries no record");
    }

    @Test
    @DisplayName("a batch read reads each chunk once and returns only what is recorded")
    void batchRead() {
        ledger.update(W, List.of(), Map.of(at(0, 1, 0), GEM, at(1, 1, 0), LAMP));
        assertEquals(Map.of(at(0, 1, 0), GEM, at(1, 1, 0), LAMP),
                ledger.get(W, List.of(at(0, 1, 0), at(1, 1, 0), at(2, 1, 0))));
    }

    @Test
    @DisplayName("removals apply before additions, so a move along a line keeps every block")
    void removalsFirst() {
        ledger.update(W, List.of(), Map.of(at(0, 5, 0), GEM, at(1, 5, 0), LAMP));
        // A push one block east: every source and destination is cleared, then the entries land.
        ledger.update(W, List.of(at(0, 5, 0), at(1, 5, 0), at(2, 5, 0)),
                Map.of(at(1, 5, 0), GEM, at(2, 5, 0), LAMP));
        assertNull(ledger.get(W, at(0, 5, 0)));
        assertEquals(GEM, ledger.get(W, at(1, 5, 0)));
        assertEquals(LAMP, ledger.get(W, at(2, 5, 0)));
    }

    @Test
    @DisplayName("an update that changes nothing writes nothing")
    void unchangedNotWritten() {
        ledger.update(W, List.of(at(0, 0, 0)), Map.of());
        assertTrue(chunks.writes.isEmpty());
        ledger.update(W, List.of(), Map.of(at(0, 0, 0), GEM));
        ledger.update(W, List.of(at(0, 0, 0)), Map.of(at(0, 0, 0), GEM));
        assertEquals(1, chunks.writes.size());
    }

    @Test
    @DisplayName("a damaged chunk record reads as nothing, and the next write replaces it")
    void damagedRecord() {
        chunks.saved.put(W + "0,0", new Cells(new int[] {1, 2}, List.of(GEM.encode())));
        assertNull(ledger.get(W, at(1, 0, 0)), "halves of different lengths");
        chunks.saved.put(W + "0,0", new Cells(new int[] {2, 1}, List.of(GEM.encode(), GEM.encode())));
        assertNull(ledger.get(W, at(1, 0, 0)), "cells out of order");
        chunks.saved.put(W + "0,0", new Cells(new int[] {1}, List.of("garbage")));
        assertNull(ledger.get(W, at(1, 0, 0)), "an entry that does not decode");
        assertTrue(ledger.get(W, List.of(at(1, 0, 0))).isEmpty());

        ledger.update(W, List.of(), Map.of(at(2, 0, 0), LAMP));
        assertEquals(LAMP, ledger.get(W, at(2, 0, 0)));

        chunks.saved.put(W + "0,0", new Cells(new int[] {1, 2}, List.of("garbage", GEM.encode())));
        assertEquals(GEM, ledger.get(W, at(2, 0, 0)), "only the cell that does not decode is lost");
        ledger.update(W, List.of(), Map.of(at(3, 0, 0), LAMP));
        assertEquals(List.of(GEM.encode(), LAMP.encode()), chunks.saved.get(W + "0,0").entries(),
                "the next write drops it");
    }

    @Test
    @DisplayName("everything lives in the chunk: a fresh ledger over the same chunks reads it all")
    void freshLedgerReads() {
        ledger.update(W, List.of(), Map.of(at(7, 100, 7), LAMP));
        CustomBlockLedger<String> restarted = new CustomBlockLedger<>(chunks);
        assertEquals(LAMP, restarted.get(W, at(7, 100, 7)));
    }
}
