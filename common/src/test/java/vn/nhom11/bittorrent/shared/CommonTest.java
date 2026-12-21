package vn.nhom11.bittorrent.shared;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.io.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class CommonTest {
    @TempDir Path temp;

    @Test void generatesHashesForPartialAndEmptyFilesAndRoundTripsJson() throws Exception {
        Path file = temp.resolve("dữ liệu.bin");
        Files.write(file, new byte[]{1, 2, 3, 4, 5});
        var metadata = TorrentGenerator.generate(file, 3, "http://localhost:8080");
        assertEquals(2, metadata.totalChunks());
        assertEquals(Hashing.sha256(new byte[]{4, 5}), metadata.chunkHashes().get(1));
        assertEquals(Hashing.sha256("dữ liệu.bin53"), metadata.fileId());
        Path torrent = temp.resolve("sample.torrent");
        TorrentGenerator.write(metadata, torrent);
        assertEquals(metadata, TorrentGenerator.read(torrent));
        Files.write(file, new byte[0]);
        assertEquals(0, TorrentGenerator.generate(file, "http://localhost:8080").totalChunks());
        assertThrows(IllegalArgumentException.class, () -> TorrentGenerator.generate(file, 0, "http://localhost:8080"));
    }

    @Test void validatesMetadataAndProtectsCollections() {
        String hash = Hashing.sha256(new byte[0]);
        var hashes = new ArrayList<>(List.of(hash));
        var m = new TorrentMetadata(Hashing.fileId("a", 1, 3), "a", 1, 3, 1, hashes, "http://localhost:8080");
        hashes.clear();
        assertEquals(1, m.chunkHashes().size());
        assertThrows(IllegalArgumentException.class, () -> new TorrentMetadata(hash, "a", 1, 3, 0, List.of(), "http://localhost"));
        assertThrows(IllegalArgumentException.class, () -> new TorrentMetadata(hash, "../a", 0, 3, 0, List.of(), "http://localhost"));
        assertThrows(IllegalArgumentException.class, () -> new TorrentMetadata(Hashing.fileId("a", 1, 3), "a", 1, 3, 1, List.of("not-a-hex-hash"), "http://localhost:8080"));
        assertThrows(IllegalArgumentException.class, () -> new TorrentMetadata(Hashing.fileId("a", 1, 3), "a", 1, 3, 1, List.of(hash), "ftp://localhost:8080"));
    }

    @Test void handlesBoundaryChunkSizesAndRejectsOversizedMetadata() throws Exception {
        // Smaller than 1 chunk
        Path small = temp.resolve("small.bin");
        Files.write(small, new byte[]{10, 20});
        var smallMeta = TorrentGenerator.generate(small, 4, "http://localhost:8080");
        assertEquals(1, smallMeta.totalChunks());
        assertEquals(2, smallMeta.chunkLength(0));

        // Exact multiple of chunk size (2 full chunks)
        Path exact = temp.resolve("exact.bin");
        Files.write(exact, new byte[]{1, 2, 3, 4, 5, 6, 7, 8});
        var exactMeta = TorrentGenerator.generate(exact, 4, "http://localhost:8080");
        assertEquals(2, exactMeta.totalChunks());
        assertEquals(4, exactMeta.chunkLength(0));
        assertEquals(4, exactMeta.chunkLength(1));
        assertEquals(Hashing.sha256(new byte[]{1, 2, 3, 4}), exactMeta.chunkHashes().get(0));
        assertEquals(Hashing.sha256(new byte[]{5, 6, 7, 8}), exactMeta.chunkHashes().get(1));
        assertThrows(IllegalArgumentException.class, () -> exactMeta.chunkLength(-1));
        assertThrows(IllegalArgumentException.class, () -> exactMeta.chunkLength(2));

        // Reject oversized metadata file (> 8 MiB)
        Path huge = temp.resolve("oversized.torrent.json");
        try (var raf = new RandomAccessFile(huge.toFile(), "rw")) {
            raf.setLength(8L * 1024 * 1024 + 16);
        }
        assertThrows(IOException.class, () -> TorrentGenerator.read(huge));
    }

    @Test void roundTripsAllWireFramesUsingStandardUtf8() throws Exception {
        var bytes = new ByteArrayOutputStream();
        var out = new DataOutputStream(bytes);
        String fileId = Hashing.sha256("file");
        WireCodec.writeRequest(out, new WireCodec.Handshake("p1", "Nguyễn", 6881, fileId));
        WireCodec.writeRequest(out, new WireCodec.ChunkRequest(fileId, 2, 512L));
        WireCodec.writeRequest(out, new WireCodec.UploadReport(123L));
        WireCodec.writeResponse(out, new WireCodec.Response(WireProtocol.OK_DATA, 2, new byte[]{1, 2}));
        WireCodec.writeResponse(out, new WireCodec.Response(WireProtocol.CHOKED, -1, new byte[0]));
        var in = new DataInputStream(new ByteArrayInputStream(bytes.toByteArray()));
        assertEquals(new WireCodec.Handshake("p1", "Nguyễn", 6881, fileId), WireCodec.readRequest(in));
        assertEquals(new WireCodec.ChunkRequest(fileId, 2, 512L), WireCodec.readRequest(in));
        assertEquals(new WireCodec.UploadReport(123L), WireCodec.readRequest(in));
        assertArrayEquals(new byte[]{1, 2}, WireCodec.readResponse(in).data());
        assertEquals(WireProtocol.CHOKED, WireCodec.readResponse(in).status());
    }

    @Test void rejectsUnboundedAndTruncatedFrames() throws Exception {
        var bytes = new ByteArrayOutputStream();
        var out = new DataOutputStream(bytes);
        out.writeInt(100);
        out.writeByte(WireCodec.VERSION);
        out.writeByte(WireProtocol.OK_DATA);
        out.writeInt(0);
        out.writeInt(Integer.MAX_VALUE);
        assertThrows(IOException.class, () -> WireCodec.readResponse(new DataInputStream(new ByteArrayInputStream(bytes.toByteArray()))));
        assertThrows(IOException.class, () -> WireCodec.readRequest(new DataInputStream(new ByteArrayInputStream(new byte[]{0, 0, 0, 2, 99, 1}))));
        assertThrows(EOFException.class, () -> WireCodec.readRequest(new DataInputStream(new ByteArrayInputStream(new byte[]{0, 0, 0, 10, 1}))));
    }
}
