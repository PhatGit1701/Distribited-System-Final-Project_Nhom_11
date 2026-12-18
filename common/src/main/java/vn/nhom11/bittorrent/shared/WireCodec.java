package vn.nhom11.bittorrent.shared;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.*;
import static vn.nhom11.bittorrent.shared.WireProtocol.*;

/** Binary peer-to-peer wire framing: int payload length, byte version, byte type, bounded payload (big endian). */
public final class WireCodec {
    public static final int VERSION = 1;
    public static final int DEFAULT_MAX_FRAME_BYTES = TorrentMetadata.MAX_CHUNK_SIZE + 16384;
    private WireCodec() {}

    public sealed interface Request permits Handshake, ChunkRequest, UploadReport {}
    public record Handshake(String peerId, String username, int listenPort, String fileId) implements Request {
        public Handshake(String peerId, String username, int listenPort) {
            this(peerId, username, listenPort, null);
        }
    }
    public record ChunkRequest(String fileId, int chunkIndex, long bytesUploadedToYou) implements Request {
        public ChunkRequest(String fileId, int chunkIndex) {
            this(fileId, chunkIndex, 0);
        }
    }
    public record UploadReport(long bytesUploadedToYou) implements Request {}
    public record Response(byte status, int chunkIndex, byte[] data) {
        public Response { data = data.clone(); }
        @Override public byte[] data() { return data.clone(); }
    }

    public static void writeRequest(DataOutputStream out, Request request) throws IOException {
        writeRequest(out, request, DEFAULT_MAX_FRAME_BYTES);
    }
    public static void writeRequest(DataOutputStream out, Request request, int max) throws IOException {
        validate(request);
        var bytes = new ByteArrayOutputStream();
        var body = new DataOutputStream(bytes);
        body.writeByte(VERSION);
        if (request instanceof Handshake h) {
            body.writeByte(HANDSHAKE);
            writeString(body, h.peerId());
            writeString(body, h.username());
            body.writeInt(h.listenPort());
            writeString(body, h.fileId() == null ? "*" : h.fileId());
        } else if (request instanceof ChunkRequest c) {
            body.writeByte(REQUEST_CHUNK);
            writeString(body, c.fileId());
            body.writeInt(c.chunkIndex());
            body.writeLong(c.bytesUploadedToYou());
        } else if (request instanceof UploadReport r) {
            body.writeByte(REPORT_UPLOAD_BYTES);
            body.writeLong(r.bytesUploadedToYou());
        }
        checkLength(bytes.size(), max);
        out.writeInt(bytes.size());
        bytes.writeTo(out);
    }

    public static Request readRequest(DataInputStream in) throws IOException {
        return readRequest(in, DEFAULT_MAX_FRAME_BYTES);
    }
    public static Request readRequest(DataInputStream in, int max) throws IOException {
        var frame = frame(in, max);
        var body = new DataInputStream(frame);
        Request request = switch (body.readByte()) {
            case HANDSHAKE -> {
                String peerId = readString(body, frame);
                String username = readString(body, frame);
                int port = body.readInt();
                String fileId = readString(body, frame);
                yield new Handshake(peerId, username, port, "*".equals(fileId) ? null : fileId);
            }
            case REQUEST_CHUNK -> new ChunkRequest(readString(body, frame), body.readInt(), body.readLong());
            case REPORT_UPLOAD_BYTES -> new UploadReport(body.readLong());
            default -> throw new IOException("Unknown message type");
        };
        exhausted(frame);
        validate(request);
        return request;
    }

    private static void validate(Request request) throws IOException {
        if (request == null) throw new IOException("Missing request");
        if (request instanceof Handshake h) {
            checkString(h.peerId());
            checkString(h.username());
            if (h.fileId() != null) checkFile(h.fileId());
            if (!h.peerId().matches("[a-zA-Z0-9_-]{1,128}") || h.listenPort() < 1 || h.listenPort() > 65535)
                throw new IOException("Invalid handshake");
        } else if (request instanceof ChunkRequest c) {
            checkFile(c.fileId());
            if (c.chunkIndex() < 0 || c.bytesUploadedToYou() < 0)
                throw new IOException("Invalid chunk request");
        } else if (request instanceof UploadReport r && r.bytesUploadedToYou() < 0) {
            throw new IOException("Negative upload report");
        }
    }

    private static void checkFile(String id) throws IOException {
        if (id == null || !id.matches("[0-9a-f]{64}")) throw new IOException("Invalid file ID");
    }

    public static void writeResponse(DataOutputStream out, Response r) throws IOException {
        writeResponse(out, r, DEFAULT_MAX_FRAME_BYTES);
    }
    public static void writeResponse(DataOutputStream out, Response r, int max) throws IOException {
        checkStatus(r.status());
        if (r.status() == OK_DATA && (r.chunkIndex() < 0 || r.data.length > TorrentMetadata.MAX_CHUNK_SIZE))
            throw new IOException("Invalid chunk response");
        if (r.status() != OK_DATA && r.data.length != 0)
            throw new IOException("Status frame cannot carry data");
        int length = r.status() == OK_DATA ? 10 + r.data.length : 2;
        checkLength(length, max);
        out.writeInt(length);
        out.writeByte(VERSION);
        out.writeByte(r.status());
        if (r.status() == OK_DATA) {
            out.writeInt(r.chunkIndex());
            out.writeInt(r.data.length);
            out.write(r.data);
        }
    }

    public static Response readResponse(DataInputStream in) throws IOException {
        return readResponse(in, DEFAULT_MAX_FRAME_BYTES);
    }
    public static Response readResponse(DataInputStream in, int max) throws IOException {
        var frame = frame(in, max);
        var body = new DataInputStream(frame);
        byte status = body.readByte();
        checkStatus(status);
        if (status != OK_DATA) {
            exhausted(frame);
            return new Response(status, -1, new byte[0]);
        }
        int index = body.readInt(), length = body.readInt();
        if (index < 0 || length < 0 || length > TorrentMetadata.MAX_CHUNK_SIZE || length != frame.remaining)
            throw new IOException("Invalid chunk length");
        byte[] data = new byte[length];
        body.readFully(data);
        exhausted(frame);
        return new Response(status, index, data);
    }

    private static Bounded frame(DataInputStream in, int max) throws IOException {
        int length = in.readInt();
        checkLength(length, max);
        var frame = new Bounded(in, length);
        if (frame.read() != VERSION) throw new IOException("Unsupported protocol version");
        return frame;
    }

    private static void checkLength(int length, int max) throws IOException {
        if (max < 6 || length < 2 || length > max - 4)
            throw new IOException("Frame exceeds configured limit or is malformed");
    }

    private static void exhausted(Bounded frame) throws IOException {
        if (frame.remaining != 0) throw new IOException("Trailing frame bytes");
    }

    private static void checkStatus(byte status) throws IOException {
        if (status != OK_DATA && status != CHOKED && status != CHUNK_NOT_FOUND && status != ERROR)
            throw new IOException("Unknown response status");
    }

    private static void checkString(String s) throws IOException {
        if (s == null || s.isBlank() || s.getBytes(StandardCharsets.UTF_8).length > MAX_STRING_BYTES)
            throw new IOException("Invalid protocol string");
    }

    private static void writeString(DataOutputStream out, String s) throws IOException {
        checkString(s);
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        out.writeInt(b.length);
        out.write(b);
    }

    private static String readString(DataInputStream in, Bounded frame) throws IOException {
        int n = in.readInt();
        if (n < 1 || n > MAX_STRING_BYTES || n > frame.remaining)
            throw new IOException("Invalid string length");
        byte[] bytes = new byte[n];
        in.readFully(bytes);
        return StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString();
    }

    private static final class Bounded extends InputStream {
        final InputStream in;
        int remaining;
        Bounded(InputStream in, int remaining) {
            this.in = in;
            this.remaining = remaining;
        }
        @Override public int read() throws IOException {
            if (remaining == 0) return -1;
            int b = in.read();
            if (b < 0) throw new EOFException();
            remaining--;
            return b;
        }
        @Override public int read(byte[] b, int off, int len) throws IOException {
            if (len == 0) return 0;
            if (remaining == 0) return -1;
            int n = in.read(b, off, Math.min(len, remaining));
            if (n < 0) throw new EOFException();
            remaining -= n;
            return n;
        }
    }
}
