package com.sarikaya.e_ticaret.messaging;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Backend'in passive declare ile soramadığı kuyrukların (okuma izni yok) boyu, yönetim API'sinden salt
 * okunur izleme (monitoring) kullanıcısıyla okunur: GET /api/queues/%2F/{kuyruk}?columns=messages.
 */
class RabbitQueueDepthsTest {
    private HttpServer server;
    private final AtomicReference<String> path = new AtomicReference<>();
    private final AtomicReference<String> auth = new AtomicReference<>();

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop(0);
        }
    }

    private String serve(int status, String body) throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            path.set(exchange.getRequestURI().getRawPath() + "?" + exchange.getRequestURI().getRawQuery());
            auth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @Test
    void readsMessageCountWithMonitoringUser() throws Exception {
        RabbitQueueDepths depths = new RabbitQueueDepths(serve(200, "{\"messages\":4}"), "panel", "panel_pw");

        assertEquals(4, depths.messages("cargo.shipment-requests.dlq"));
        assertEquals("/api/queues/%2F/cargo.shipment-requests.dlq?columns=messages", path.get());
        assertEquals("Basic " + Base64.getEncoder().encodeToString("panel:panel_pw".getBytes(StandardCharsets.UTF_8)),
                auth.get());
    }

    @Test
    void missingQueueFails() throws Exception {
        RabbitQueueDepths depths = new RabbitQueueDepths(serve(404, "{\"error\":\"Object Not Found\"}"), "panel", "pw");

        assertThrows(IllegalStateException.class, () -> depths.messages("payments.unrouted"));
    }

    /** Yeni kuyrukta istatistik birkaç saniye gelmez: sayı bilinmiyor sayılır (0 denmez). */
    @Test
    void noStatisticsYetFails() throws Exception {
        RabbitQueueDepths depths = new RabbitQueueDepths(serve(200, "{}"), "panel", "pw");

        assertThrows(IllegalStateException.class, () -> depths.messages("payments.unrouted"));
    }

    @Test
    void notConfiguredFailsWithoutAsking() {
        RabbitQueueDepths depths = new RabbitQueueDepths("http://127.0.0.1:1", "panel", "");

        assertThrows(IllegalStateException.class, () -> depths.messages("payments.unrouted"));
    }
}
