package com.sarikaya.e_ticaret.payment.client;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.sarikaya.e_ticaret.exception.BadRequestException;
import com.sarikaya.e_ticaret.exception.NotRefundableException;
import com.sarikaya.e_ticaret.exception.PaymentServiceUnavailableException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.math.BigDecimal;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * IyzicoService'e senkron HTTP istemcisi. Backend iyzico ile artık doğrudan konuşmaz.
 * Bu istemciden kart yalnızca 3D ödemede (startPayment gövdesinde) geçer ve backend'de hiçbir yere
 * yazılmaz, loglanmaz. 2D ödeme bu istemciyi kullanmaz: kart outbox ve RabbitMQ ile gider (bkz.
 * PaymentService.requestTwoDCharge, OutboxRelay). Ödeme Formu'nda kart backend'e hiç gelmez.
 */
@Component
public class IyzicoServiceClient {
    private static final Logger log = LoggerFactory.getLogger(IyzicoServiceClient.class);

    private final RestClient http;
    private final RestClient supersededHttp;

    @Autowired
    public IyzicoServiceClient(
            @Value("${iyzico-service.url:http://localhost:8081}") String baseUrl,
            @Value("${iyzico-service.token:}") String token,
            RestClient.Builder builder) {
        this(baseUrl, token, builder, Duration.ofSeconds(180), Duration.ofSeconds(10));
    }

    /**
     * readTimeout: tüm çağrılar (iyzico'nun kendi zaman aşımı 140 sn; servis cevabını beklerken ondan
     * önce vazgeçmeyelim). supersededReadTimeout: yalnızca forwardSupersededCheckoutForm.
     */
    IyzicoServiceClient(String baseUrl, String token, RestClient.Builder builder,
                        Duration readTimeout, Duration supersededReadTimeout) {
        // Spring'in hazır builder'ı izleme (traceparent başlığı) ve ölçümleri ekler. Builder değişken
        // olduğundan kısa zaman aşımlı istemci kopyasından kurulur.
        this.supersededHttp = build(builder.clone(), baseUrl, token, supersededReadTimeout);
        this.http = build(builder, baseUrl, token, readTimeout);
    }

    private static RestClient build(RestClient.Builder builder, String baseUrl, String token, Duration readTimeout) {
        HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(readTimeout);
        return builder
                .baseUrl(baseUrl)
                .requestFactory(requestFactory)
                .defaultHeader("X-Internal-Token", token)
                .build();
    }

    /**
     * Ödemeyi başlatır (3D: kart bu isteğin gövdesinde gider; Ödeme Formu: kart yoktur). async = true
     * ise servis iyzico'yu beklemeden 202 ile döner ve sonuç RabbitMQ olayıyla gelir; ancak PaymentService
     * kartlı 2D'yi bu yoldan değil kuyruktan gönderdiği için bugün bu metodu hep async = false ile çağırır.
     */
    public AttemptResult startPayment(String idempotencyKey, StartPayment request, boolean async) {
        return call(() -> http.post().uri("/payments")
                .header("Idempotency-Key", idempotencyKey)
                .headers(headers -> {
                    if (async) {
                        headers.add("Prefer", "respond-async");
                    }
                })
                .contentType(MediaType.APPLICATION_JSON)
                .body(request)
                .retrieve()
                .body(AttemptResult.class));
    }

    public AttemptResult getAttempt(UUID attemptId) {
        return call(() -> http.get().uri("/payments/{id}", attemptId)
                .retrieve()
                .body(AttemptResult.class));
    }

    /** iyzico Ödeme Formu dönüşü: servis token'ı doğrular ve sonucu iyzico'ya sorar. */
    public AttemptResult completeCheckoutForm(UUID attemptId, String token) {
        return call(() -> http.post().uri("/payments/{id}/checkout-form-complete", attemptId)
                .contentType(MediaType.APPLICATION_JSON)
                .body(new CheckoutFormCallback(token))
                .retrieve()
                .body(AttemptResult.class));
    }

    /**
     * Kaydı bizde bulunmayan (yerine yenisi gelmiş ya da uydurma) deneme için Ödeme Formu dönüşünü
     * iyzico-service'e iletir. Uç herkese açık olduğundan kısa okuma zaman aşımıyla (varsayılan 10 sn)
     * çalışır; süre dolarsa PaymentServiceUnavailableException fırlar. İstek gövdesi completeCheckoutForm
     * ile aynıdır.
     */
    public AttemptResult forwardSupersededCheckoutForm(UUID attemptId, String token) {
        return call(() -> supersededHttp.post().uri("/payments/{id}/checkout-form-complete", attemptId)
                .contentType(MediaType.APPLICATION_JSON)
                .body(new CheckoutFormCallback(token))
                .retrieve()
                .body(AttemptResult.class));
    }

    public AttemptResult completeThreeDS(UUID attemptId, ThreeDSCallback callback) {
        return call(() -> http.post().uri("/payments/{id}/threeds-complete", attemptId)
                .contentType(MediaType.APPLICATION_JSON)
                .body(callback)
                .retrieve()
                .body(AttemptResult.class));
    }

    public AttemptResult refund(UUID attemptId, String clientIp) {
        return call(() -> http.post().uri("/payments/{id}/refund", attemptId)
                .contentType(MediaType.APPLICATION_JSON)
                .body(new RefundBody(clientIp))
                .retrieve()
                .body(AttemptResult.class));
    }

    public void refundLegacy(String iyzicoPaymentId, BigDecimal amount, String clientIp, Long orderId) {
        call(() -> http.post().uri("/legacy-refunds")
                .contentType(MediaType.APPLICATION_JSON)
                .body(new LegacyRefundBody(iyzicoPaymentId, amount, clientIp, orderId))
                .retrieve()
                .toBodilessEntity());
    }

    /** Servisin RFC 9457 hatalarını kullanıcıya gösterilecek mesajlara çevirir. */
    private static <T> T call(Supplier<T> request) {
        try {
            return request.get();
        } catch (RestClientResponseException error) {
            ProblemDetail problem = error.getResponseBodyAs(ProblemDetail.class);
            String type = problem == null || problem.getType() == null ? "" : problem.getType().getPath();
            String detail = problem == null ? null : problem.getDetail();
            log.warn("IyzicoService hata döndü: {} {} {}", error.getStatusCode(), type, detail);
            throw switch (type) {
                case "/problems/payment-in-progress", "/problems/order-has-active-attempt" -> new BadRequestException(
                        "Bu sipariş için ödeme zaten işleniyor. Birkaç saniye sonra Siparişlerim sayfasını kontrol edin.");
                case "/problems/idempotency-key-reused" -> new BadRequestException(
                        "Ödeme isteği değişti. Sayfayı yenileyip tekrar deneyin.");
                case "/problems/not-refundable" -> new NotRefundableException(detail);
                case "/problems/provider-failed", "/problems/callback-rejected" -> new BadRequestException(detail);
                case "/problems/provider-not-configured" -> new BadRequestException("iyzico API anahtarları yapılandırılmamış.");
                default -> new PaymentServiceUnavailableException();
            };
        } catch (ResourceAccessException unreachable) {
            log.warn("IyzicoService'e ulaşılamadı: {}", unreachable.getMessage());
            throw new PaymentServiceUnavailableException();
        }
    }

    // ---------------------------------------------------------------- istek/cevap gövdeleri

    /** Tutarlar JSON'da metin olarak gider ("25.00"): karşı taraf float'a çevirmesin. */
    /** mode: "checkout-form" (kart yok, iyzico formu) veya "direct" (kart bilgisiyle). */
    public record StartPayment(Long orderId, @JsonFormat(shape = JsonFormat.Shape.STRING) BigDecimal amount, boolean threeDS, String clientIp,
                               Buyer buyer, Address address, List<BasketItem> items, Card card, String mode) {
    }

    public record Buyer(String id, String firstName, String lastName, String email, String phone,
                        String identityNumber, String city, String address) {
    }

    public record Address(String contactName, String city, String address) {
    }

    public record BasketItem(String id, String name, @JsonFormat(shape = JsonFormat.Shape.STRING) BigDecimal price) {
    }

    public record Card(String holderName, String number, String expireMonth, String expireYear, String cvc) {
        @Override
        public String toString() {
            String last4 = number == null || number.length() < 4 ? "" : number.substring(number.length() - 4);
            return "Card[**** " + last4 + "]";
        }
    }

    public record ThreeDSCallback(String status, String paymentId, String conversationData,
                                  String conversationId, String mdStatus, String signature) {
    }

    /** status: CREATED | SENT | AWAITING_3DS | CONFIRM_SENT | SUCCEEDED | FAILED | VERIFYING | REFUNDED */
    public record AttemptResult(UUID attemptId, Long orderId, String status, String iyzicoPaymentId,
                                String failureReason, String traceId, String threeDSHtmlContent,
                                String checkoutFormContent) {
    }

    private record CheckoutFormCallback(String token) {
    }

    private record RefundBody(String clientIp) {
    }

    private record LegacyRefundBody(String iyzicoPaymentId, @JsonFormat(shape = JsonFormat.Shape.STRING) BigDecimal amount, String clientIp, Long orderId) {
    }
}
