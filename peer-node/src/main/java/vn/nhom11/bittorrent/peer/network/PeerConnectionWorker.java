package vn.nhom11.bittorrent.peer.network;

import vn.nhom11.bittorrent.peer.repository.ChunkStore;
import vn.nhom11.bittorrent.peer.service.TitForTatManager;
import vn.nhom11.bittorrent.shared.*;
import java.io.*;
import java.net.Socket;
import static vn.nhom11.bittorrent.shared.WireProtocol.*;

/**
 * Student 2 — Worker thread handling an incoming peer TCP connection:
 * Validates handshake, enforces Tit-for-Tat upload policy, reads local disk blocks, and sends chunks.
 */
public final class PeerConnectionWorker implements Runnable {
    private final Socket socket;
    private final ChunkStore store;
    private final TitForTatManager policy;
    private final BandwidthLimiter uploadLimiter;
    private final PeerTcpServer.UploadListener uploadListener;

    public PeerConnectionWorker(Socket socket, ChunkStore store, TitForTatManager policy) {
        this(socket, store, policy, null, null);
    }

    public PeerConnectionWorker(Socket socket, ChunkStore store, TitForTatManager policy, BandwidthLimiter uploadLimiter) {
        this(socket, store, policy, uploadLimiter, null);
    }

    public PeerConnectionWorker(Socket socket, ChunkStore store, TitForTatManager policy,
                                BandwidthLimiter uploadLimiter, PeerTcpServer.UploadListener uploadListener) {
        this.socket = socket;
        this.store = store;
        this.policy = policy;
        this.uploadLimiter = uploadLimiter;
        this.uploadListener = uploadListener;
    }

    @Override
    public void run() {
        try (socket;
             var in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
             var out = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream()))) {
            WireCodec.Request first = WireCodec.readRequest(in);
            if (!(first instanceof WireCodec.Handshake handshake)) {
                status(out, ERROR);
                return;
            }
            policy.registerPeer(handshake.peerId());
            while (!socket.isClosed() && !Thread.currentThread().isInterrupted()) {
                WireCodec.Request request;
                try {
                    request = WireCodec.readRequest(in);
                } catch (EOFException e) {
                    return;
                }
                if (request instanceof WireCodec.Handshake) {
                    status(out, ERROR);
                    return;
                } else if (request instanceof WireCodec.UploadReport report) {
                    policy.recordReportedContribution(handshake.peerId(), report.bytesUploadedToYou());
                } else if (request instanceof WireCodec.ChunkRequest chunk) {
                    if (handshake.fileId() != null && !handshake.fileId().equals(chunk.fileId())) {
                        status(out, ERROR);
                        return;
                    }
                    policy.recordReportedContribution(handshake.peerId(), chunk.bytesUploadedToYou());
                    var file = store.get(chunk.fileId());
                    if (file == null || !file.shareable()
                            || chunk.chunkIndex() >= file.metadata().totalChunks()
                            || !file.hasChunk(chunk.chunkIndex())) {
                        status(out, REJECT);
                        continue;
                    }
                    if (!policy.mayUpload(handshake.peerId(), file.complete())) {
                        status(out, CHOKED);
                        continue;
                    }
                    byte[] bytes = file.readChunk(chunk.chunkIndex());
                    if (uploadLimiter != null) {
                        uploadLimiter.acquire(bytes.length);
                    }
                    WireCodec.writeResponse(out, new WireCodec.Response(OK_DATA, chunk.chunkIndex(), bytes));
                    out.flush();
                    policy.recordUpload(handshake.peerId(), bytes.length);
                    if (uploadListener != null) {
                        String remoteName = handshake.username() != null && !handshake.username().isBlank() ? handshake.username() : handshake.peerId();
                        String remoteAddr = socket.getInetAddress() != null ? socket.getInetAddress().getHostAddress() + ":" + handshake.listenPort() : "remote";
                        try {
                            uploadListener.onChunkUploaded(file.metadata().fileName(), chunk.chunkIndex(), bytes.length, remoteName, remoteAddr);
                        } catch (RuntimeException ignored) {}
                    }
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException | IllegalArgumentException ignored) {
            // Connection closed or malformed request
        }
    }

    private static void status(DataOutputStream out, byte status) throws IOException {
        WireCodec.writeResponse(out, new WireCodec.Response(status, -1, new byte[0]));
        out.flush();
    }
}
