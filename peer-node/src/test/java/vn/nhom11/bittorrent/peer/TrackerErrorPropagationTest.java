package vn.nhom11.bittorrent.peer;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import vn.nhom11.bittorrent.peer.client.HttpTrackerClient;
import vn.nhom11.bittorrent.peer.exception.TrackerException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import static org.junit.jupiter.api.Assertions.*;

class TrackerErrorPropagationTest {
    @Test void preservesStructuredTrackerErrorInsteadOfParsingMessage() throws Exception {
        var error = requestFailure(409, "{\"code\":\"CONFLICT\",\"message\":\"Conflicting metadata\",\"status\":409}");
        assertEquals(409, error.getStatus(), "The actual HTTP status is authoritative");
        assertEquals("CONFLICT", error.getCode());
        assertEquals("Conflicting metadata", error.getMessage());
    }

    @Test void nonJsonUpstreamFailureDoesNotExposeResponseBody() throws Exception {
        var error = requestFailure(503, "<html>database password secret</html>");
        assertEquals(503, error.getStatus());
        assertEquals("TRACKER_ERROR", error.getCode());
        assertEquals("Tracker request failed", error.getMessage());
    }

    private TrackerException requestFailure(int status, String body) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/tracker/torrents", exchange -> {
            try (exchange) {
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        try (var client = new HttpTrackerClient("http://127.0.0.1:" + server.getAddress().getPort())) {
            return assertThrows(TrackerException.class, client::list);
        } finally {
            server.stop(0);
        }
    }
}
