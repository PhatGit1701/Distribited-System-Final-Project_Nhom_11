package vn.nhom11.bittorrent.peer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import vn.nhom11.bittorrent.peer.repository.ChunkStore;
import vn.nhom11.bittorrent.shared.*;
import java.nio.file.*;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.*;

class ChunkStoreRecoveryTest {
    @TempDir Path temp;
    @Test void rebuildsMissingBitfieldFromVerifiedContentAcrossRestart() throws Exception {
        var metadata = metadata();
        Path root = temp.resolve("store");
        Path directory = root.resolve(metadata.fileId());
        try (var store = new ChunkStore(root)) {
            var file = store.prepare(metadata);
            file.writeVerified(0, new byte[]{1,2});
            file.writeVerified(2, new byte[]{5});
        }
        Files.delete(directory.resolve("bitfield.bin"));
        try (var restarted = new ChunkStore(root)) {
            var file = restarted.get(metadata.fileId());
            assertEquals(Set.of(0,2), file.availableChunks());
            assertArrayEquals(new byte[]{5}, file.readChunk(2));
            assertEquals(1, restarted.all().size());
        }
        try (var restarted = new ChunkStore(root)) {
            assertEquals(Set.of(0,2), restarted.get(metadata.fileId()).availableChunks());
        }
    }
    TorrentMetadata metadata() throws Exception {
        Path source = temp.resolve("source.bin");
        Files.write(source, new byte[]{1,2,3,4,5});
        return TorrentGenerator.generate(source, 2, "http://localhost:8080");
    }
    @Test void reloadsPartialBitfieldWithoutRedownloadingVerifiedChunks() throws Exception {
        var metadata = metadata();
        Path root = temp.resolve("store");
        try (var store = new ChunkStore(root)) {
            var file = store.prepare(metadata);
            file.writeVerified(0, new byte[]{1,2});
            file.writeVerified(2, new byte[]{5});
            // Open before close: durability must not depend on graceful shutdown.
            try (var restarted = new ChunkStore(root)) {
                assertNotNull(restarted.get(metadata.fileId()));
                var recovered = restarted.prepare(metadata);
                assertEquals(Set.of(0,2), recovered.availableChunks());
                assertFalse(recovered.complete());
                assertArrayEquals(new byte[]{5}, recovered.readChunk(2));
                assertEquals(1, restarted.all().size());
            }
        }
    }
    @Test void clearsCorruptAndTruncatedChunksAndPersistsCorrectedBitfield() throws Exception {
        var metadata = metadata();
        Path root = temp.resolve("store");
        Path content;
        try (var store = new ChunkStore(root)) {
            var file = store.prepare(metadata); content = file.path();
            file.writeVerified(0,new byte[]{1,2});
            file.writeVerified(1,new byte[]{3,4});
            file.writeVerified(2,new byte[]{5});
        }
        Files.write(content,new byte[]{1,2,9,4});
        try (var store = new ChunkStore(root)) {
            var file = store.prepare(metadata);
            assertEquals(Set.of(0),file.availableChunks());
            assertFalse(file.complete());
            assertThrows(java.io.IOException.class,()->file.readChunk(1));
        }
        // Restoring bytes alone must not resurrect chunks whose bits were cleared.
        Files.write(content,new byte[]{1,2,3,4,5});
        try (var store = new ChunkStore(root)) {
            assertEquals(Set.of(0),store.prepare(metadata).availableChunks());
        }
    }
    @Test void stagedSeedRemainsPrivateAcrossRestartUntilAnnounced() throws Exception {
        var metadata = metadata(); Path root=temp.resolve("store");
        try(var store=new ChunkStore(root)) {
            store.stageSeed(temp.resolve("source.bin"),2,metadata.trackerUrl());
        }
        try(var store=new ChunkStore(root)) {
            assertTrue(store.all().isEmpty());
            var file=store.get(metadata.fileId());
            assertNotNull(file); assertTrue(file.complete());
            assertFalse(file.shareable());
            file.announce();
        }
        try(var store=new ChunkStore(root)) { assertEquals(1,store.all().size()); }
    }
    @Test void explicitlyPreparingRecoveredStagedDataMakesItShareable() throws Exception {
        var metadata=metadata();Path root=temp.resolve("store");
        try(var store=new ChunkStore(root)) { store.stageSeed(temp.resolve("source.bin"),2,metadata.trackerUrl()); }
        try(var store=new ChunkStore(root)) {
            assertFalse(store.get(metadata.fileId()).shareable());
            var downloading=store.prepare(metadata);
            assertTrue(downloading.shareable());
            assertEquals(Set.of(0,1,2),downloading.availableChunks());
        }
        try(var store=new ChunkStore(root)) { assertTrue(store.get(metadata.fileId()).shareable()); }
    }
}
