package com.vaultsens.sdk;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** completeUpload waits through the API's 202 "still finishing" answer for large files. */
class CompleteUploadTest {
    private HttpServer server;
    private final List<String> calls = new ArrayList<>();

    private static String session(String status, String extra) {
        return "{\"id\":\"u1\",\"size\":10,\"partSize\":5,\"totalParts\":2,\"receivedParts\":[1,2],\"status\":\"" + status + "\"" + extra + "}";
    }

    /** Serves the given [status, body] responses in order. */
    private VaultSensClient client(String[][] script) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            calls.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath());
            String[] step = script[Math.min(calls.size(), script.length) - 1];
            byte[] bytes = step[1].getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(Integer.parseInt(step[0]), bytes.length);
            try (var out = exchange.getResponseBody()) { out.write(bytes); }
        });
        server.start();
        VaultSensClient c = new VaultSensClient("http://127.0.0.1:" + server.getAddress().getPort(), "key", "secret");
        c.setRetries(0);
        return c;
    }

    @AfterEach
    void stop() { if (server != null) server.stop(0); }

    @Test
    void returnsFileImmediatelyOn201() throws IOException {
        var c = client(new String[][]{{"201", "{\"data\":{\"_id\":\"f1\"}}"}});
        assertEquals("f1", c.completeUpload("u1", Duration.ZERO, Duration.ofSeconds(5)).path("data").path("_id").asText());
    }

    @Test
    void pollsAfter202UntilCompleted() throws IOException {
        var c = client(new String[][]{
            {"202", "{\"data\":" + session("completing", "") + "}"},
            {"200", "{\"data\":" + session("completing", "") + "}"},
            {"200", "{\"data\":" + session("completed", ",\"file\":{\"_id\":\"f2\"}") + "}"}});
        assertEquals("f2", c.completeUpload("u1", Duration.ZERO, Duration.ofSeconds(5)).path("data").path("_id").asText());
        assertEquals(List.of("POST /api/v1/uploads/u1/complete", "GET /api/v1/uploads/u1", "GET /api/v1/uploads/u1"), calls);
    }

    @Test
    void keepsWaitingAfterGatewayTimeout() throws IOException {
        var c = client(new String[][]{
            {"524", "{\"message\":\"timeout\"}"},
            {"200", "{\"data\":" + session("completed", ",\"file\":{\"_id\":\"f3\"}") + "}"}});
        assertEquals("f3", c.completeUpload("u1", Duration.ZERO, Duration.ofSeconds(5)).path("data").path("_id").asText());
    }

    @Test
    void resumesWhenCompletingWasInterrupted() throws IOException {
        var c = client(new String[][]{
            {"202", "{\"data\":" + session("completing", "") + "}"},
            {"200", "{\"data\":" + session("open", ",\"error\":{\"status\":500,\"message\":\"interrupted\"}") + "}"},
            {"201", "{\"data\":{\"_id\":\"f4\"}}"}});
        assertEquals("f4", c.completeUpload("u1", Duration.ZERO, Duration.ofSeconds(5)).path("data").path("_id").asText());
        assertEquals(2, calls.stream().filter(x -> x.startsWith("POST")).count());
    }

    @Test
    void throwsWhenTheBackgroundJobFails() throws IOException {
        var c = client(new String[][]{
            {"202", "{\"data\":" + session("completing", "") + "}"},
            {"200", "{\"data\":" + session("failed", ",\"error\":{\"status\":415,\"message\":\"File type mismatch\"}") + "}"}});
        var e = assertThrows(VaultSensException.class, () -> c.completeUpload("u1", Duration.ZERO, Duration.ofSeconds(5)));
        assertEquals(415, e.getStatus());
    }
}
