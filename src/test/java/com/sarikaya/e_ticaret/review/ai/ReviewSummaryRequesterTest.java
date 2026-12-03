package com.sarikaya.e_ticaret.review.ai;

import com.sarikaya.e_ticaret.IntegrationTest;
import com.sarikaya.e_ticaret.review.ReviewTestData;
import com.sarikaya.e_ticaret.review.service.ReviewModeration;
import com.sarikaya.e_ticaret.review.service.ReviewStatsService;
import com.sarikaya.e_ticaret.user.repository.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.amqp.AmqpIOException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * P13: özet isteği gönderici. En az 5 yayındaki metinli yorum ve son değişiklikten 5 dk sonra istek gider;
 * gövde yalnız yayındaki metinli yorumları "önerilen" sırada (en faydalı, eşitlikte en yeni) ilk 20 olarak taşır,
 * kişisel veri taşımaz ve şemaya uyar. Yayın başarısızsa işaret değişmez; yanıtsız istek expiresAt geçince yeniden
 * gönderilir. Yorum metni loga yazılmaz.
 */
@IntegrationTest
@ExtendWith(OutputCaptureExtension.class)
class ReviewSummaryRequesterTest {
    static final String REQUESTS_QUEUE = "review-ai.summary-requests";
    private static final Instant T0 = Instant.parse("2026-11-01T10:00:00Z");

    @Autowired private JdbcTemplate jdbc;
    @Autowired private NamedParameterJdbcTemplate namedJdbc;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private RabbitTemplate rabbit;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private ReviewSummaryRequester requester;
    @Autowired private ReviewAiEventHandler handler;
    @Autowired private ReviewStatsService stats;
    @Autowired private ReviewModeration moderation;
    @Autowired private UserRepository users;

    private final JsonMapper json = JsonMapper.builder().build();
    private ReviewTestData data;
    private long product;

    @BeforeEach
    void setUp() {
        data = new ReviewTestData(jdbc);
        product = data.product();
        drain();
    }

    @AfterEach
    void tearDown() {
        data.cleanup();
    }

    @Test
    void fourTextReviewsAreNotEnough() {
        textReviews(4);
        data.review(product, data.user("Metinsiz", "Bir"), 5, null, "PUBLISHED");
        data.review(product, data.user("Metinsiz", "İki"), 4, null, "PUBLISHED");
        recompute();
        settle();

        requester.requestDue();

        assertNull(requestFor(product, 500));
        assertEquals(0L, statsColumn("summary_requested_version"));
    }

    @Test
    void fiveTextReviewsSendAnAnonymousSnapshotOfPublishedReviewsOnly(CapturedOutput output) throws IOException {
        long author = data.userWithDistinctId("Zeynepnur", "Karacaoğlu");
        data.contactDetails(author, "zeynep.gizli@example.com", "05329998877");
        List<Long> published = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            long user = i == 0 ? author : data.user("Yazan", "Kişi");
            published.add(data.review(product, user, 4 + (i % 2), "Yayındaki yorum metni numara " + i, "PUBLISHED"));
        }
        data.review(product, data.user("Metinsiz", "Bir"), 1, null, "PUBLISHED");
        data.review(product, data.user("Metinsiz", "İki"), 2, null, "PUBLISHED");
        data.review(product, data.user("Gizli", "Yazan"), 1, "GIZLENMIS-YORUM-METNI burada", "HIDDEN");
        data.review(product, data.user("İnceleme", "Yazan"), 1, "INCELEMEDEKI-YORUM-METNI burada", "IN_REVIEW");
        data.review(product, data.user("Silinen", "Yazan"), 1, "SILINMIS-YORUM-METNI burada", "DELETED");
        data.review(product, data.user("Reddedilen", "Yazan"), 1, "REDDEDILMIS-YORUM-METNI burada", "REJECTED");
        recompute();
        settle();

        requester.requestDue();

        Message message = requestFor(product, 5_000);
        assertNotNull(message, "istek gönderilmeli");
        String raw = new String(message.getBody(), StandardCharsets.UTF_8);
        JsonNode body = json.readTree(raw);

        // Sözleşme: şemaya uyar, AMQP özellikleri gövdeyle aynı.
        assertEquals(List.of(), JsonSchemaSubset.validate(schema(), body));
        assertEquals(body.get("messageId").asString(), message.getMessageProperties().getMessageId());
        assertEquals("ReviewSummaryRequested", message.getMessageProperties().getType());
        assertEquals("application/json", message.getMessageProperties().getContentType());
        assertEquals(MessageDeliveryMode.PERSISTENT, message.getMessageProperties().getReceivedDeliveryMode());

        JsonNode d = body.get("data");
        assertEquals(product, d.get("productId").asLong());
        assertEquals("tr", d.get("language").asString());
        assertEquals(1, d.get("contentVersion").asLong());
        assertEquals(1200, d.get("maxSummaryChars").asInt());
        assertEquals(5, d.get("totalPublishedTextReviews").asInt());
        // Puanlar metinsizler dahil: 4,5,4,5,4 + 1 + 2 = 25 / 7 = 3,57.
        assertEquals("3.57", d.get("averageRating").decimalValue().toPlainString());
        JsonNode dist = d.get("ratingDistribution");
        assertEquals(List.of(1, 1, 0, 3, 2), List.of(dist.get("1").asInt(), dist.get("2").asInt(),
                dist.get("3").asInt(), dist.get("4").asInt(), dist.get("5").asInt()));
        assertEquals(5, d.get("reviews").size());
        List<Long> sentIds = new ArrayList<>();
        d.get("reviews").forEach(r -> sentIds.add(r.get("reviewId").asLong()));
        assertTrue(sentIds.containsAll(published) && published.containsAll(sentIds), sentIds.toString());
        Duration ttl = Duration.between(Instant.parse(body.get("occurredAt").asString()),
                Instant.parse(d.get("expiresAt").asString()));
        assertEquals(Duration.ofHours(6), ttl);

        // Yayında olmayan yorumların metni yok.
        for (String hidden : List.of("GIZLENMIS", "INCELEMEDEKI", "SILINMIS", "REDDEDILMIS")) {
            assertFalse(raw.contains(hidden), hidden + " gövdeye girmemeli");
        }
        // KVKK: isim, kullanıcı adı, e-posta, telefon, kullanıcı id'si yok.
        for (String personal : List.of("Zeynepnur", "Karacaoğlu", "Karacao", data.username(author),
                "zeynep.gizli", "05329998877", String.valueOf(author), "userId", "displayName", "B**** G**")) {
            assertFalse(raw.contains(personal), personal + " gövdeye girmemeli");
        }

        // İşaret: bu içerik sürümü istendi; yanıt beklenen süre kaydedildi.
        assertEquals(1L, statsColumn("summary_requested_version"));
        assertEquals(body.get("messageId").asString(), jdbc.queryForObject(
                "SELECT summary_request_id::text FROM product_review_stats WHERE product_id = ?", String.class, product));
        assertEquals(Instant.parse(d.get("expiresAt").asString()), jdbc.queryForObject(
                "SELECT summary_request_expires_at FROM product_review_stats WHERE product_id = ?",
                Timestamp.class, product).toInstant());

        // Yorum metni loga yazılmaz.
        assertFalse(output.getAll().contains("Yayındaki yorum metni"), "yorum metni loga yazılmamalı");
    }

    @Test
    void firstTwentyInRecommendedOrder() {
        // 23 metinli yorum: faydalı sayısı i % 4, oluşturma zamanı T0 + i dakika.
        List<long[]> rows = new ArrayList<>(); // {id, helpful, minute}
        for (int i = 0; i < 23; i++) {
            long id = data.review(product, data.user("Yazan", "Kişi"), 3, "Sıralama yorumu metni " + i, "PUBLISHED");
            jdbc.update("UPDATE product_reviews SET helpful_count = ?, created_at = ? WHERE id = ?",
                    i % 4, Timestamp.from(T0.plusSeconds(60L * i)), id);
            rows.add(new long[]{id, i % 4, i});
        }
        recompute();
        settle();

        requester.requestDue();

        JsonNode d = json.readTree(requestFor(product, 5_000).getBody()).get("data");
        assertEquals(23, d.get("totalPublishedTextReviews").asInt());
        List<Long> expected = rows.stream()
                .sorted((a, b) -> a[1] != b[1] ? Long.compare(b[1], a[1]) : Long.compare(b[2], a[2]))
                .limit(20).map(r -> r[0]).toList();
        List<Long> actual = new ArrayList<>();
        d.get("reviews").forEach(r -> actual.add(r.get("reviewId").asLong()));
        assertEquals(expected, actual);
    }

    @Test
    void waitsFiveMinutesAfterTheLastChange() {
        textReviews(5); // son değişiklik şimdi

        requester.requestDue();

        assertNull(requestFor(product, 500));
        assertEquals(0L, statsColumn("summary_requested_version"));
    }

    @Test
    void publishFailureLeavesTheMarkAndTheNextRunSends() {
        textReviews(5); // bekleme süresi dolmadı: uygulamanın kendi zamanlanmış turu bu ürüne dokunmaz
        RabbitTemplate broken = mock(RabbitTemplate.class);
        when(broken.invoke(any())).thenThrow(new AmqpIOException(new IOException("broker kapalı")));

        newRequester(broken).requestDue();

        assertEquals(0L, statsColumn("summary_requested_version"));
        assertNull(jdbc.queryForObject("SELECT summary_request_id FROM product_review_stats WHERE product_id = ?",
                UUID.class, product));

        newRequester(rabbit).requestDue();

        assertNotNull(requestFor(product, 5_000));
        assertEquals(1L, statsColumn("summary_requested_version"));
    }

    /** Hata metni (ve nedenlerinin metni) yorum içerebilir: loga yalnız hata sınıfları yazılır. */
    @Test
    void failureTextIsNotLogged(CapturedOutput output) {
        textReviews(5);
        RabbitTemplate broken = mock(RabbitTemplate.class);
        when(broken.invoke(any())).thenThrow(new IllegalStateException("GizliYorumMetni", new IOException("GizliNeden")));

        newRequester(broken).requestDue();

        assertTrue(output.getAll().contains("IllegalStateException"));
        assertFalse(output.getAll().contains("GizliYorumMetni"));
        assertFalse(output.getAll().contains("GizliNeden"));
    }

    /** Süresi dolan isteğin tekrarı: kalıcı hata, yayın onayı ile işaret arasında gelir. */
    @Test
    void permanentFailureOfAResentRequestBeforeTheMarkIsKept() {
        textReviews(5);
        newRequester(rabbit).requestDue();
        requestFor(product, 5_000);
        jdbc.update("UPDATE product_review_stats SET summary_request_expires_at = now() - interval '1 second' WHERE product_id = ?",
                product);
        RabbitTemplate fast = mock(RabbitTemplate.class);
        when(fast.invoke(any())).thenAnswer(call -> {
            Object result = rabbit.invoke(call.getArgument(0));
            String id = json.readTree(requestFor(product, 5_000).getBody()).get("messageId").asString();
            handler.handle(new ReviewSummaryFailed(UUID.randomUUID().toString(), Instant.now(), null,
                    UUID.fromString(id), product, 1, "INVALID_REQUEST", false, null));
            return result;
        });

        newRequester(fast).requestDue();

        assertEquals(1L, statsColumn("summary_answered_version"));
    }

    @Test
    void unansweredRequestIsResentAfterItExpires() {
        textReviews(5);
        settle();
        requester.requestDue();
        String first = json.readTree(requestFor(product, 5_000).getBody()).get("messageId").asString();

        requester.requestDue();
        assertNull(requestFor(product, 500), "yanıt süresi dolmadan yeniden gönderilmez");

        // review_ai kuyruğunu boşalttı ya da servis expiresAt geçince yanıt vermedi.
        jdbc.update("UPDATE product_review_stats SET summary_request_expires_at = now() - interval '1 second' WHERE product_id = ?",
                product);
        requester.requestDue();

        JsonNode again = json.readTree(requestFor(product, 5_000).getBody());
        assertNotEquals(first, again.get("messageId").asString());
        assertEquals(1, again.get("data").get("contentVersion").asLong());
        assertEquals(again.get("messageId").asString(), jdbc.queryForObject(
                "SELECT summary_request_id::text FROM product_review_stats WHERE product_id = ?", String.class, product));
    }

    @Test
    void answeredRequestIsNotResent() {
        textReviews(5);
        settle();
        requester.requestDue();
        assertNotNull(requestFor(product, 5_000));
        jdbc.update("""
                UPDATE product_review_stats SET summary_answered_version = 1,
                       summary_request_expires_at = now() - interval '1 second' WHERE product_id = ?""", product);

        requester.requestDue();

        assertNull(requestFor(product, 500));
    }

    @Test
    void newContentIsRequestedAgain() {
        List<Long> ids = textReviews(5);
        settle();
        requester.requestDue();
        assertNotNull(requestFor(product, 5_000));

        jdbc.update("UPDATE product_reviews SET body = 'Düzenlenmiş yorum metni burada' WHERE id = ?", ids.getFirst());
        recompute();
        settle();
        requester.requestDue();

        assertEquals(2, json.readTree(requestFor(product, 5_000).getBody()).get("data").get("contentVersion").asLong());
    }

    @Test
    void inactiveProductIsNotRequested() {
        textReviews(5);
        settle();
        jdbc.update("UPDATE products SET active = false WHERE id = ?", product);

        requester.requestDue();

        assertNull(requestFor(product, 500));
    }

    @Test
    void adminHideRequestsANewSummaryWithoutWaiting() {
        List<Long> ids = textReviews(6);
        settle();
        requester.requestDue();
        assertNotNull(requestFor(product, 5_000));
        jdbc.update("UPDATE product_reviews SET body = 'GIZLENECEK-YORUM metni' WHERE id = ?", ids.getFirst());
        recompute();
        settle();
        requester.requestDue();
        assertNotNull(requestFor(product, 5_000));

        moderation.hide(users.findById(data.user("Yönetici", "Kişi", "ADMIN")).orElseThrow(), ids.getFirst(), "Uygunsuz");
        requester.requestDue(); // 5 dk beklenmez

        Message message = requestFor(product, 5_000);
        assertNotNull(message, "gizlemeden sonra istek hemen gitmeli");
        String raw = new String(message.getBody(), StandardCharsets.UTF_8);
        assertFalse(raw.contains("GIZLENECEK-YORUM"));
        assertEquals(Boolean.FALSE, jdbc.queryForObject(
                "SELECT summary_urgent FROM product_review_stats WHERE product_id = ?", Boolean.class, product));
    }

    // ------------------------------------------------------------------ yardımcılar

    private ReviewSummaryRequester newRequester(RabbitTemplate template) {
        return new ReviewSummaryRequester(namedJdbc, transactionManager, template, objectMapper,
                Duration.ZERO, Duration.ofHours(6), 1200);
    }

    private List<Long> textReviews(int count) {
        List<Long> ids = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            ids.add(data.review(product, data.user("Yazan", "Kişi"), 5, "Güzel ürün, tavsiye ederim " + i, "PUBLISHED"));
        }
        recompute();
        return ids;
    }

    /** Son değişiklik 10 dk önceymiş gibi: bekleme süresi dolmuş. */
    private void settle() {
        jdbc.update("UPDATE product_review_stats SET content_changed_at = now() - interval '10 minutes' WHERE product_id = ?",
                product);
    }

    private void recompute() {
        new TransactionTemplate(transactionManager).executeWithoutResult(s -> {
            stats.lockStats(product);
            stats.recompute(product);
        });
    }

    private long statsColumn(String name) {
        return jdbc.queryForObject("SELECT " + name + " FROM product_review_stats WHERE product_id = ?", Long.class, product);
    }

    /** Kuyruktaki bu ürüne ait ilk isteği döner (başka ürünlerinkini atar); yoksa null. */
    private Message requestFor(long productId, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            Message message = rabbit.receive(REQUESTS_QUEUE, 200);
            if (message != null && json.readTree(message.getBody()).get("data").get("productId").asLong() == productId) {
                return message;
            }
        }
        return null;
    }

    private void drain() {
        while (rabbit.receive(REQUESTS_QUEUE) != null) {
            // önceki testlerden kalan istekler
        }
    }

    private JsonNode schema() throws IOException {
        return json.readTree(Files.readString(ReviewAiContractFilesTest.CONTRACT
                .resolve(ReviewAiContractFilesTest.REQUESTED + ".schema.json")));
    }
}
