package com.sarikaya.e_ticaret.payment.client;

import com.sarikaya.e_ticaret.exception.PaymentServiceUnavailableException;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * B3: kaydı bulunmayan (herkese açık uçtan rastgele de gelebilen) Ödeme Formu dönüşü iyzico-service'e
 * kısa okuma zaman aşımıyla iletilir; servis yavaşsa servlet thread'i uzun süre tutulmaz.
 * Bilinen dönüşün (completeCheckoutForm) zaman aşımı uzun kalır.
 */
class IyzicoServiceClientTimeoutTest {
    private HttpServer server;
    private IyzicoServiceClient client;

    @BeforeEach
    void startSlowService() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try {
                Thread.sleep(1_500);   // yavaş iyzico-service
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            byte[] body = "{\"status\":\"SUCCEEDED\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        client = new IyzicoServiceClient("http://127.0.0.1:" + server.getAddress().getPort(), "t",
                RestClient.builder(), Duration.ofSeconds(10), Duration.ofMillis(300));
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void supersededFormReturnGivesUpAfterTheShortTimeout() {
        long started = System.nanoTime();

        assertThrows(PaymentServiceUnavailableException.class,
                () -> client.forwardSupersededCheckoutForm(UUID.randomUUID(), "tok"));

        long elapsedMs = (System.nanoTime() - started) / 1_000_000;
        assertTrue(elapsedMs < 1_400, "kısa zaman aşımında vazgeçmeliydi, süren: " + elapsedMs + " ms");
    }

    @Test
    void knownFormReturnKeepsTheLongTimeout() {
        assertEquals("SUCCEEDED", client.completeCheckoutForm(UUID.randomUUID(), "tok").status());
    }
}
