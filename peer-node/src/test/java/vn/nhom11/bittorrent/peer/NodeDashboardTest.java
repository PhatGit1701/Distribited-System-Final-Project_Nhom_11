package vn.nhom11.bittorrent.peer;

import com.fasterxml.jackson.databind.*;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.messaging.converter.MappingJackson2MessageConverter;
import org.springframework.messaging.simp.stomp.*;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.messaging.WebSocketStompClient;
import vn.nhom11.bittorrent.shared.*;
import java.lang.reflect.Type;
import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(30)
class NodeDashboardTest {
    @TempDir Path temp;

    @Test void webSocketReceivesRealChunkHashesAndSources() throws Exception {
        var json = new ObjectMapper().findAndRegisterModules();
        byte[] data = {1, 2, 3, 4, 5};
        Path source = temp.resolve("sample.bin");
        Files.write(source, data);
        var metadata = TorrentGenerator.generate(source, 3, "http://localhost");
        try (var seed = new ParallelDownloadManagerTest.TestPeer("seed", (socket, r) ->
                ParallelDownloadManagerTest.send(socket, r.chunkIndex(), Arrays.copyOfRange(data, r.chunkIndex() * 3,
                        r.chunkIndex() * 3 + metadata.chunkLength(r.chunkIndex()))))) {
            var http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            http.createContext("/api", exchange -> {
                try (exchange) {
                    String path = exchange.getRequestURI().getPath();
                    Object result;
                    if (path.equals("/api/tracker/torrents")) result = List.of(metadata);
                    else if (path.startsWith("/api/tracker/torrents/")) result = metadata;
                    else if (path.startsWith("/api/tracker/swarm/")) result = List.of(seed.info(2));
                    else if (path.startsWith("/api/tracker/availability/")) result = Map.of(
                            "fileId", metadata.fileId(), "availability", List.of(1, 0), "unavailableChunks", List.of(1));
                    else result = Map.of("ok", true);
                    byte[] bytes = json.writeValueAsBytes(result);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, bytes.length);
                    exchange.getResponseBody().write(bytes);
                }
            });
            http.start();
            try (var context = new SpringApplicationBuilder(PeerApplication.class).run(
                    "--server.port=0", "--peer.tcp.port=0", "--peer.id=dashboard",
                    "--peer.storage=" + temp.resolve("storage"),
                    "--peer.tracker-url=http://127.0.0.1:" + http.getAddress().getPort())) {
                int port = ((ServletWebServerApplicationContext) context).getWebServer().getPort();
                String base = "http://127.0.0.1:" + port;
                try (var client = HttpClient.newHttpClient()) {
                    var availability = client.send(HttpRequest.newBuilder(URI.create(base + "/api/node/availability/" + metadata.fileId()))
                            .GET().build(), HttpResponse.BodyHandlers.ofString());
                    assertEquals(200, availability.statusCode(), availability.body());
                    var counts = json.readTree(availability.body());
                    assertEquals(metadata.fileId(), counts.path("fileId").asText());
                    assertEquals(1, counts.path("availability").get(0).asInt());
                    assertEquals(0, counts.path("availability").get(1).asInt());

                    var stomp = new WebSocketStompClient(new StandardWebSocketClient());
                    var converter = new MappingJackson2MessageConverter();
                    converter.setObjectMapper(json);
                    stomp.setMessageConverter(converter);
                    var scheduler = new org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler();
                    scheduler.initialize();
                    stomp.setTaskScheduler(scheduler);
                    var messages = new LinkedBlockingQueue<JsonNode>();
                    StompSession session = null;
                    try {
                        session = stomp.connectAsync("ws://127.0.0.1:" + port + "/ws", new StompSessionHandlerAdapter() {}).get(5, TimeUnit.SECONDS);
                        session.subscribe("/topic/node-events", new StompFrameHandler() {
                            public Type getPayloadType(StompHeaders h) { return JsonNode.class; }
                            public void handleFrame(StompHeaders h, Object payload) { messages.add((JsonNode) payload); }
                        });
                        JsonNode probe = null;
                        for (int i = 0; i < 30 && probe == null; i++) {
                            JsonNode next = messages.poll(100, TimeUnit.MILLISECONDS);
                            if (next != null && next.path("type").asText().equals("SYNC")) probe = next;
                        }
                        assertNotNull(probe, "WebSocket subscription must receive a SYNC message");
                        var download = client.send(HttpRequest.newBuilder(URI.create(base + "/api/node/downloads"))
                                .header("Content-Type", "application/json")
                                .POST(HttpRequest.BodyPublishers.ofString("{\"fileId\":\"" + metadata.fileId() + "\"}")).build(),
                                HttpResponse.BodyHandlers.ofString());
                        assertEquals(202, download.statusCode(), download.body());
                        Set<Integer> received = new HashSet<>();
                        long sequence = 0, until = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
                        while (received.size() < 2 && System.nanoTime() < until) {
                            JsonNode event = messages.poll(1, TimeUnit.SECONDS);
                            if (event == null) continue;
                            assertTrue(event.get("sequence").asLong() > sequence);
                            sequence = event.get("sequence").asLong();
                            if (event.path("type").asText().equals("CHUNK") && event.path("chunk").path("status").asText().equals("COMPLETED")) {
                                var chunk = event.get("chunk");
                                int index = chunk.get("chunkIndex").asInt();
                                assertEquals(metadata.chunkHashes().get(index), chunk.get("sha256Hash").asText());
                                assertEquals("seed", chunk.get("sourceUsername").asText());
                                assertTrue(chunk.get("sourceEndpoint").asText().startsWith("127.0.0.1:"));
                                assertEquals(metadata.fileId(), event.get("fileId").asText());
                                received.add(index);
                            }
                        }
                        assertEquals(Set.of(0, 1), received);
                        var exported = client.send(HttpRequest.newBuilder(URI.create(base + "/api/node/files/" + metadata.fileId()))
                                .GET().build(), HttpResponse.BodyHandlers.ofByteArray());
                        assertEquals(200, exported.statusCode());
                        assertArrayEquals(data, exported.body());
                    } finally {
                        if (session != null && session.isConnected()) session.disconnect();
                        stomp.stop();
                        scheduler.shutdown();
                    }
                }
            } finally {
                http.stop(0);
            }
        }
    }
}
