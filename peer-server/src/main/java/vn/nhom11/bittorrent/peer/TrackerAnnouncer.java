package vn.nhom11.bittorrent.peer;

import com.fasterxml.jackson.databind.ObjectMapper;
import vn.nhom11.bittorrent.shared.*;
import java.io.IOException;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.*;

/** Registers a seed and refreshes its soft-state presence every five seconds. */
public final class TrackerAnnouncer implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger(TrackerAnnouncer.class.getName());
    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final ChunkStore store;
    private final String base, peerId, username, address;
    private final int port;

    public TrackerAnnouncer(ChunkStore store, String trackerUrl, String peerId, String username, String address, int port) {
        this.store = store;
        this.base = trackerUrl.replaceAll("/+$", "");
        this.peerId = peerId;
        this.username = username;
        this.address = address;
        this.port = port;
    }

    public void start() throws IOException, InterruptedException {
        announce();
        timer.scheduleWithFixedDelay(() -> {
            try {
                int status = heartbeat(null);
                if (status == 404) announce();
                else if (status / 100 != 2) LOG.warning("Heartbeat HTTP " + status);
            } catch (IOException e) {
                LOG.log(Level.WARNING, "Tracker unavailable", e);
            } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }, 5, 5, TimeUnit.SECONDS);
    }

    private void announce() throws IOException, InterruptedException {
        if (store.isComplete()) {
            register();
        } else {
            int status = heartbeat("started");
            if (status / 100 != 2) throw new IOException("Tracker heartbeat HTTP " + status);
        }
    }

    private void register() throws IOException, InterruptedException {
        String query = "?peerId=" + encode(peerId) + "&username=" + encode(username)
                + "&ipAddress=" + encode(address) + "&tcpPort=" + port;
        int status = post("/torrents" + query, store.metadata());
        if (status / 100 != 2) throw new IOException("Tracker registration HTTP " + status);
    }

    private int heartbeat(String event) throws IOException, InterruptedException {
        return post("/heartbeat", new HeartbeatRequest(peerId, username, address, port,
                store.metadata().fileId(), store.availableChunks(), event));
    }

    private int post(String path, Object body) throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(URI.create(base + "/api/tracker" + path))
                .timeout(Duration.ofSeconds(5)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build();
        return http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    private static String encode(String text) { return URLEncoder.encode(text, StandardCharsets.UTF_8); }

    @Override public void close() {
        if (!closed.compareAndSet(false, true)) return;
        timer.shutdownNow();
        try { heartbeat("stopped"); }
        catch (IOException e) { LOG.fine("Could not notify tracker of stop"); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        http.close();
    }
}
