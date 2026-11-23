package vn.nhom11.bittorrent.shared;

import java.util.Objects;
import java.util.Set;

/** Periodic soft-state heartbeat announcing active chunks held by a peer. */
public record HeartbeatRequest(String peerId, String username, String ipAddress, int tcpPort,
                               String fileId, Set<Integer> availableChunks, String event) {
    public HeartbeatRequest(String peerId, String username, String ipAddress, int tcpPort,
                            String fileId, Set<Integer> availableChunks) {
        this(peerId, username, ipAddress, tcpPort, fileId, availableChunks, null);
    }
    public HeartbeatRequest {
        if (availableChunks != null && availableChunks.stream().anyMatch(Objects::isNull))
            throw new IllegalArgumentException("Invalid availableChunks");
        if (availableChunks != null) availableChunks = Set.copyOf(availableChunks);
    }
}
