package vn.nhom11.bittorrent.peer.dto;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** DTOs for the Client-Server vs. P2P speed benchmark comparison. */
public record BenchmarkReport(int fileSizeMb, int chunkSizeKb, int uploadLimitMbPerSec,
                              Instant completedAt, List<Row> rows) {
    public record Request(Integer fileSizeMb, Integer uploadLimitMbPerSec, List<Integer> peerCounts) {}

    public record Row(int peers, long fileSizeBytes,
                      long clientServerMs, double clientServerMbPerSec,
                      long p2pMs, double p2pMbPerSec,
                      double speedup) {}

    public record LiveResult(String fileId, String fileName, long fileSizeBytes, int totalChunks,
                             int activePeerCount, String singleSourcePeer,
                             long singleSourceMs, double singleSourceMbPerSec,
                             long multiPeerMs, double multiPeerMbPerSec,
                             double speedup, Map<String, Integer> chunksPerPeer, Instant completedAt) {}
}
