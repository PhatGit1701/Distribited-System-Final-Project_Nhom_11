package vn.nhom11.bittorrent.shared;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import vn.nhom11.bittorrent.shared.exception.AppException;
import vn.nhom11.bittorrent.shared.exception.ErrorCode;
import vn.nhom11.bittorrent.shared.exception.ErrorResponse;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class ProtocolAndRecordValidationTest {
    @TempDir Path temp;

    @Test
    void wireCodecSupportsWildcardHandshakeAndDefensivelyCopiesResponsePayload() throws Exception {
        var buffer = new ByteArrayOutputStream();
        var out = new DataOutputStream(buffer);

        // Handshake without specific fileId encodes "*" on the wire and decodes back to null
        WireCodec.writeRequest(out, new WireCodec.Handshake("peer_01", "Alice", 6881));
        byte[] rawPayload = new byte[]{10, 20, 30, 40};
        var response = new WireCodec.Response(WireProtocol.OK_DATA, 0, rawPayload);
        rawPayload[0] = 99; // Mutating caller array must not mutate Response
        assertEquals(10, response.data()[0]);
        response.data()[0] = 88; // Mutating returned array must not mutate internal state
        assertEquals(10, response.data()[0]);

        WireCodec.writeResponse(out, response);
        WireCodec.writeResponse(out, new WireCodec.Response(WireProtocol.CHUNK_NOT_FOUND, -1, new byte[0]));
        WireCodec.writeResponse(out, new WireCodec.Response(WireProtocol.ERROR, -1, new byte[0]));

        var in = new DataInputStream(new ByteArrayInputStream(buffer.toByteArray()));
        var decodedHandshake = (WireCodec.Handshake) WireCodec.readRequest(in);
        assertNull(decodedHandshake.fileId());
        assertEquals("peer_01", decodedHandshake.peerId());
        assertEquals(6881, decodedHandshake.listenPort());

        var decodedOk = WireCodec.readResponse(in);
        assertEquals(WireProtocol.OK_DATA, decodedOk.status());
        assertArrayEquals(new byte[]{10, 20, 30, 40}, decodedOk.data());
        assertEquals(WireProtocol.CHUNK_NOT_FOUND, WireCodec.readResponse(in).status());
        assertEquals(WireProtocol.ERROR, WireCodec.readResponse(in).status());
    }

    @Test
    void wireCodecRejectsInvalidHandshakesNegativeCreditsAndNonEmptyErrorFrames() {
        var out = new DataOutputStream(new ByteArrayOutputStream());
        String validFileId = Hashing.sha256("sample");

        // Invalid peerId characters and invalid listenPort
        assertThrows(IOException.class, () ->
                WireCodec.writeRequest(out, new WireCodec.Handshake("bad peer!", "user", 6881, validFileId)));
        assertThrows(IOException.class, () ->
                WireCodec.writeRequest(out, new WireCodec.Handshake("peer-1", "user", 0, validFileId)));
        assertThrows(IOException.class, () ->
                WireCodec.writeRequest(out, new WireCodec.Handshake("peer-1", "user", 70000, validFileId)));

        // Invalid fileId or negative chunkIndex / negative upload bytes
        assertThrows(IOException.class, () ->
                WireCodec.writeRequest(out, new WireCodec.ChunkRequest("not-sha256", 0, 0)));
        assertThrows(IOException.class, () ->
                WireCodec.writeRequest(out, new WireCodec.ChunkRequest(validFileId, -1, 0)));
        assertThrows(IOException.class, () ->
                WireCodec.writeRequest(out, new WireCodec.ChunkRequest(validFileId, 0, -5)));
        assertThrows(IOException.class, () ->
                WireCodec.writeRequest(out, new WireCodec.UploadReport(-1)));

        // Status frames other than OK_DATA must never carry payload bytes
        assertThrows(IOException.class, () ->
                WireCodec.writeResponse(out, new WireCodec.Response(WireProtocol.CHOKED, -1, new byte[]{1})));
        assertThrows(IOException.class, () ->
                WireCodec.writeResponse(out, new WireCodec.Response((byte) 0x7F, -1, new byte[0])));
    }

    @Test
    void wireCodecRejectsFramesWithTrailingUnconsumedBytesOrUnknownType() throws Exception {
        // Unknown request message type 0x55
        var unknownReq = new ByteArrayOutputStream();
        var out1 = new DataOutputStream(unknownReq);
        out1.writeInt(2);
        out1.writeByte(WireCodec.VERSION);
        out1.writeByte(0x55);
        assertThrows(IOException.class, () ->
                WireCodec.readRequest(new DataInputStream(new ByteArrayInputStream(unknownReq.toByteArray()))));

        // CHOKED status frame with extra unexpected trailing byte
        var trailingResp = new ByteArrayOutputStream();
        var out2 = new DataOutputStream(trailingResp);
        out2.writeInt(3);
        out2.writeByte(WireCodec.VERSION);
        out2.writeByte(WireProtocol.CHOKED);
        out2.writeByte(0x00);
        assertThrows(IOException.class, () ->
                WireCodec.readResponse(new DataInputStream(new ByteArrayInputStream(trailingResp.toByteArray()))));
    }

    @Test
    void recordsAndErrorContractsEnforceImmutabilityAndStatusMapping() throws Exception {
        Set<Integer> mutableChunks = new HashSet<>(Set.of(0, 2));
        var hb = new HeartbeatRequest("peer-1", "alice", "127.0.0.1", 6881, Hashing.sha256("f"), mutableChunks, "started");
        mutableChunks.add(99);
        assertEquals(Set.of(0, 2), hb.availableChunks());
        assertThrows(UnsupportedOperationException.class, () -> hb.availableChunks().add(3));

        Set<Integer> withNull = new HashSet<>();
        withNull.add(null);
        assertThrows(IllegalArgumentException.class, () ->
                new HeartbeatRequest("peer-1", "alice", "127.0.0.1", 6881, Hashing.sha256("f"), withNull));

        var peerInfo = new PeerNodeInfo("peer-1", "alice", "127.0.0.1", 6881, null, Instant.now());
        assertTrue(peerInfo.availableChunks().isEmpty());

        Path sample = temp.resolve("max-chunk-check.bin");
        Files.write(sample, new byte[]{1, 2, 3});
        assertThrows(IllegalArgumentException.class, () ->
                TorrentGenerator.generate(sample, TorrentMetadata.MAX_CHUNK_SIZE + 1, "http://localhost:8080"));

        assertEquals(ErrorCode.NOT_FOUND, ErrorCode.forStatus(404));
        assertEquals(ErrorCode.CONFLICT, ErrorCode.forStatus(409));
        assertEquals(ErrorCode.INTERNAL_ERROR, ErrorCode.forStatus(503));
        var appEx = new AppException(ErrorCode.TORRENT_NOT_FOUND, "Custom missing torrent");
        var errResp = ErrorResponse.of(appEx.getErrorCode(), appEx.getMessage(), "/api/tracker/torrents/x");
        assertEquals(404, errResp.status());
        assertEquals("TORRENT_NOT_FOUND", errResp.code());
        assertEquals("Custom missing torrent", errResp.message());
    }
}
