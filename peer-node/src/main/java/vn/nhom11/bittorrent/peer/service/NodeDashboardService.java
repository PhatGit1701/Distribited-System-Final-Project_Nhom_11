package vn.nhom11.bittorrent.peer.service;
import vn.nhom11.bittorrent.peer.event.NodeEventHub;
import vn.nhom11.bittorrent.peer.client.HttpTrackerClient;
import vn.nhom11.bittorrent.peer.repository.ChunkStore;

import org.springframework.stereotype.Service;
import vn.nhom11.bittorrent.shared.*;
import vn.nhom11.bittorrent.shared.exception.*;
import java.io.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

@Service
public class NodeDashboardService implements AutoCloseable {
    private record Job(String fileId, AtomicBoolean cancelled) {}
    private final PeerRuntime runtime;
    private final HttpTrackerClient tracker;
    private final ParallelDownloadManager downloader;
    private final ChunkStore store;
    private final NodeEventHub events;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> new Thread(r, "node-download-coordinator"));
    private Job job;

    public NodeDashboardService(PeerRuntime runtime, HttpTrackerClient tracker, ParallelDownloadManager downloader, ChunkStore store, NodeEventHub events) {
        this.runtime = runtime; this.tracker = tracker; this.downloader = downloader; this.store = store; this.events = events;
    }
    public synchronized NodeEventHub.DownloadView start(String fileId) throws IOException {
        if (job != null) throw new AppException(ErrorCode.DOWNLOAD_CONFLICT, "Another download is active");
        TorrentMetadata metadata = tracker.metadata(fileId);
        String selfPeerId = runtime.identity().peerId();
        var remotePeers = tracker.swarm(fileId).stream()
                .filter(p -> !p.peerId().equals(selfPeerId) && p.tcpPort() > 0 && p.tcpPort() <= 65535)
                .toList();
        var existing = store.get(fileId);
        boolean redownload = existing != null && existing.complete();
        int unavailableChunks = 0;
        for (int i = 0; i < metadata.totalChunks(); i++) {
            if (!redownload && existing != null && existing.hasChunk(i)) continue;
            int chunkIndex = i;
            boolean hasOnlineSource = remotePeers.stream().anyMatch(p -> p.availableChunks().contains(chunkIndex));
            if (!hasOnlineSource) unavailableChunks++;
        }
        if (unavailableChunks > 0) {
            String reason = remotePeers.isEmpty()
                    ? "Cannot download \"" + metadata.fileName() + "\": no online peers are sharing this file (availability = 0)."
                    : "Cannot download \"" + metadata.fileName() + "\": " + unavailableChunks + " chunk(s) have 0 online sources.";
            throw new AppException(ErrorCode.CONFLICT, reason);
        }
        if (redownload) {
            // Re-downloading an already completed file on the dashboard starts a fresh network transfer
            store.evict(fileId);
        }
        Job next = new Job(fileId, new AtomicBoolean());
        NodeEventHub.DownloadView view = events.begin(metadata);
        job = next;
        executor.submit(() -> {
            try {
                if (next.cancelled().get()) throw new InterruptedIOException("Download cancelled");
                events.status(fileId, "DOWNLOADING", null);
                runtime.download(fileId, next.cancelled()::get);
                events.status(fileId, "COMPLETED", null);
            } catch (IOException | RuntimeException e) {
                events.status(fileId, next.cancelled().get() ? "CANCELLED" : "FAILED", e.getMessage());
            } finally {
                synchronized (this) {
                    if (job == next) job = null;
                    notifyAll();
                }
            }
        });
        return view;
    }
    public synchronized void cancel(String fileId) {
        if (job == null || !job.fileId().equals(fileId)) throw new AppException(ErrorCode.DOWNLOAD_CONFLICT, "This download is not active");
        job.cancelled().set(true); downloader.cancel();
    }
    public synchronized boolean isDownloading(String fileId) {
        return job != null && job.fileId().equals(fileId);
    }
    public synchronized void cancelAndAwait(String fileId) {
        if (job == null || !job.fileId().equals(fileId)) return;
        job.cancelled().set(true);
        downloader.cancel();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (job != null && job.fileId().equals(fileId) && System.nanoTime() < deadline) {
            try { wait(50); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
        }
    }
    public synchronized boolean active() { return job != null; }
    @Override public void close() {
        synchronized (this) { if (job != null) { job.cancelled().set(true); downloader.cancel(); } }
        executor.shutdown();
        try { if (!executor.awaitTermination(15, TimeUnit.SECONDS)) executor.shutdownNow(); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
