package vn.nhom11.bittorrent.peer;

import java.time.*;
import java.util.*;
import java.util.logging.Logger;

/** Windowed tit-for-tat for incomplete peers; rotating fair slots for complete seeders. */
public final class UploadPolicy {
    private static final Logger LOG = Logger.getLogger(UploadPolicy.class.getName());
    private final int preferredSlots;
    private final Duration window;
    private final Clock clock;
    private final Map<String, Long> received = new HashMap<>();
    private final Set<String> interested = new HashSet<>();
    private Set<String> allowed = Set.of();
    private long epoch = Long.MIN_VALUE;
    private int rotation;
    private boolean complete;

    public UploadPolicy(int preferredSlots, Duration window, Clock clock) {
        if (preferredSlots < 1 || window.isZero() || window.isNegative() || window.toMillis() < 1)
            throw new IllegalArgumentException("Invalid upload policy");
        this.preferredSlots = preferredSlots;
        this.window = window;
        this.clock = Objects.requireNonNull(clock);
    }

    /** Called by the local downloader only after the downloaded chunk passes verification. */
    public synchronized void recordVerifiedDownload(String peerId, long bytes) {
        if (peerId == null || peerId.isBlank() || bytes < 0) throw new IllegalArgumentException();
        refresh(false);
        received.merge(peerId, bytes, (a, b) -> a > Long.MAX_VALUE - b ? Long.MAX_VALUE : a + b);
    }

    public synchronized boolean canUpload(String peerId, boolean seeder) {
        boolean fresh = interested.add(peerId);
        boolean changed = refresh(seeder);
        if (fresh && !changed && allowed.size() < preferredSlots + 1) {
            Set<String> next = new HashSet<>(allowed);
            next.add(peerId);
            updateSlots(next);
        }
        return allowed.contains(peerId);
    }

    private boolean refresh(boolean seeder) {
        long current = Math.floorDiv(clock.millis(), window.toMillis());
        if (current == epoch && seeder == complete) return false;
        if (current != epoch) {
            if (epoch != Long.MIN_VALUE) rotation++;
            // Keep locally verified credits for the immediately preceding window.
            if (epoch == Long.MIN_VALUE || current != epoch + 1) received.clear();
            epoch = current;
        }
        complete = seeder;
        List<String> peers = new ArrayList<>(interested);
        peers.sort(Comparator.naturalOrder());
        LinkedHashSet<String> selected = new LinkedHashSet<>();
        if (!peers.isEmpty()) {
            int start = Math.floorMod(rotation, peers.size());
            if (seeder) {
                for (int i = 0; i < Math.min(preferredSlots + 1, peers.size()); i++)
                    selected.add(peers.get((start + i) % peers.size()));
            } else {
                List<String> ranked = new ArrayList<>(peers);
                ranked.sort(Comparator.<String>comparingLong(p -> received.getOrDefault(p, 0L)).reversed()
                        .thenComparingInt(p -> Math.floorMod(peers.indexOf(p) - start, peers.size())));
                for (int i = 0; i < Math.min(preferredSlots, ranked.size()); i++) selected.add(ranked.get(i));
                for (int i = 0; i < peers.size(); i++) {
                    String optimistic = peers.get((start + i) % peers.size());
                    if (selected.add(optimistic)) break;
                }
            }
        }
        updateSlots(selected);
        received.clear();
        return true;
    }

    public synchronized void disconnected(String peerId) {
        interested.remove(peerId);
        Set<String> next = new HashSet<>(allowed);
        next.remove(peerId);
        updateSlots(next);
    }

    private void updateSlots(Set<String> next) {
        Set<String> copy = Set.copyOf(next);
        if (!copy.equals(allowed)) LOG.info("Upload slots: " + copy);
        allowed = copy;
    }

    public synchronized Set<String> slots() { return allowed; }
}
