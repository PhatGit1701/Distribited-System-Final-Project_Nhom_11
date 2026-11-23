package vn.nhom11.bittorrent.shared;
import java.util.List;
/** Global eligible source count for every chunk, indexed by chunk number. */
public record SwarmAvailability(String fileId, List<Integer> availability, List<Integer> unavailableChunks) {
    public SwarmAvailability {
        availability=List.copyOf(availability);
        unavailableChunks=List.copyOf(unavailableChunks);
    }
}
