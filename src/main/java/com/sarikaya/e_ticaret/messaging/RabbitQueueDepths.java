package com.sarikaya.e_ticaret.messaging;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;

/**
 * Backend'in okuma izni olmadığı kuyrukların mesaj sayısı (ör. kart komutlarının durabildiği payments.unrouted,
 * cargo.shipment-requests.dlq). RabbitMQ 4'te passive declare de okuma/yazma izni istediği için bunlar AMQP ile
 * sorulamaz; sayı yönetim API'sinden salt okunur izleme (monitoring etiketli panel) kullanıcısıyla okunur:
 * GET /api/queues/%2F/{kuyruk}?columns=messages. Bu kullanıcı mesaj okuyamaz ve yayın yapamaz; backend'e kuyruk
 * okuma izni verilmez.
 *
 * Şifre verilmemişse, API yanıt vermezse (2 sn), kuyruk yoksa ya da istatistik henüz yoksa IllegalStateException
 * fırlar; ölçümler bunu NaN'a çevirir. Şifre ve yetki başlığı hiçbir zaman loga ya da hata mesajına yazılmaz.
 */
@Component
public class RabbitQueueDepths {
    private static final Duration TIMEOUT = Duration.ofSeconds(2);

    private final String baseUrl;
    private final String authorization;
    private final HttpClient http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(TIMEOUT)
            .build();
    private final JsonMapper json = JsonMapper.builder().build();

    public RabbitQueueDepths(@Value("${rabbitmq.management.url}") String baseUrl,
                             @Value("${rabbitmq.monitor.username}") String username,
                             @Value("${rabbitmq.monitor.password:}") String password) {
        this.baseUrl = baseUrl.replaceAll("/+$", "");
        this.authorization = password.isEmpty() ? null : "Basic " + Base64.getEncoder()
                .encodeToString((username + ":" + password).getBytes(StandardCharsets.UTF_8));
    }

    public long messages(String queue) {
        if (authorization == null) {
            throw new IllegalStateException("RabbitMQ izleme kullanıcısının şifresi verilmedi");
        }
        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + "/api/queues/%2F/"
                        + URLEncoder.encode(queue, StandardCharsets.UTF_8) + "?columns=messages"))
                .header("Authorization", authorization)
                .timeout(TIMEOUT)
                .GET()
                .build();
        HttpResponse<String> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException unreachable) {
            throw new IllegalStateException("RabbitMQ yönetim API'sine ulaşılamadı", unreachable);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("RabbitMQ yönetim API'si beklenirken kesildi", interrupted);
        }
        if (response.statusCode() != 200) {
            throw new IllegalStateException(queue + " kuyruğu sorulamadı: HTTP " + response.statusCode());
        }
        JsonNode messages = json.readTree(response.body()).get("messages");
        if (messages == null || !messages.isNumber()) {
            throw new IllegalStateException(queue + " kuyruğunun istatistiği henüz yok");
        }
        return messages.asLong();
    }
}
