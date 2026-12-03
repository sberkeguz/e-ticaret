package com.sarikaya.e_ticaret.review.ai;

import com.sarikaya.e_ticaret.IntegrationTest;
import com.sarikaya.e_ticaret.review.ReviewTestData;
import com.sarikaya.e_ticaret.review.entity.NameDisplay;
import com.sarikaya.e_ticaret.review.entity.RejectReason;
import com.sarikaya.e_ticaret.review.ReviewException;
import com.sarikaya.e_ticaret.review.service.ReviewInput;
import com.sarikaya.e_ticaret.review.service.ReviewModeration;
import com.sarikaya.e_ticaret.review.service.ReviewService;
import com.sarikaya.e_ticaret.review.service.ReviewStatsService;
import com.sarikaya.e_ticaret.user.entity.User;
import com.sarikaya.e_ticaret.user.repository.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.AmqpIOException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * QA: rastgele yazma/gizleme/geri çekme/istek/yanıt sırası. Değişmez: görünen özetin dayandığı her yorum hâlâ
 * yayında ve metinli. Canlılık: ortalık durulunca en az 5 metinli yorum varsa kutu yeniden açılır.
 */
@IntegrationTest
class ReviewAiModelQaTest {
    private static final String REQUESTS_QUEUE = "review-ai.summary-requests";
    private static final String CLEAN = "Müşteriler ürünün tazeliğini ve paketlemesini övüyor.";

    @Autowired private JdbcTemplate jdbc;
    @Autowired private NamedParameterJdbcTemplate namedJdbc;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private RabbitTemplate rabbit;
    @Autowired private ObjectMapper json;
    @Autowired private ReviewAiEventHandler handler;
    @Autowired private ReviewSummaries summaries;
    @Autowired private ReviewStatsService stats;
    @Autowired private ReviewModeration moderation;
    @Autowired private ReviewService service;
    @Autowired private UserRepository users;

    /** Servise ulaşan istek: kimlik, sürüm, dayandığı yorumlar. */
    private record Request(UUID id, long version, Set<Long> reviews) { }

    private final Map<UUID, Request> requests = new ConcurrentHashMap<>();
    /** Gönderim sırası: rastgele kimlikli haritanın sırası her koşuda değişirdi, tohum sabit kalmazdı. */
    private final List<Request> sentOrder = new java.util.concurrent.CopyOnWriteArrayList<>();
    private ReviewTestData data;
    private long product;
    private User admin;
    private final Map<Long, User> owners = new HashMap<>();
    private final List<Long> ids = new ArrayList<>();

    @BeforeEach
    void setUp() {
        data = new ReviewTestData(jdbc);
        product = data.product();
        admin = users.findById(data.user("Yönetici", "Kişi", "ADMIN")).orElseThrow();
        for (int i = 0; i < 8; i++) {
            User owner = users.findById(data.user("Yazan", "Kişi")).orElseThrow();
            long id = data.review(product, owner.getId(), 5, "Güzel ürün, tavsiye ederim " + i, "PUBLISHED");
            ids.add(id);
            owners.put(id, owner);
        }
        new TransactionTemplate(transactionManager).executeWithoutResult(s -> {
            stats.lockStats(product);
            stats.recompute(product);
        });
        drain();
        requests.clear();
        sentOrder.clear();
    }

    @AfterEach
    void tearDown() {
        data.cleanup();
    }

    @Test
    void randomSequencesKeepTheInvariantAndRecover() {
        int visibleSteps = 0;
        for (long seed = 1; seed <= 24; seed++) {
            Random random = new Random(seed);
            StringBuilder trace = new StringBuilder("tohum " + seed + ":");
            for (int step = 0; step < 60; step++) {
                trace.append(' ').append(randomStep(random));
                assertInvariant(trace);
                visibleSteps += summaries.visible(product, 5).isPresent() ? 1 : 0;
                assertTrue(column("content_version") >= column("summary_min_version"), trace.toString());
            }
            settle(trace.toString());
        }
        System.out.println("P13QA görünür adım " + visibleSteps);
        assertTrue(visibleSteps > 50, "görünür adım: " + visibleSteps);
    }

    /** Her geri çekme içerik sürümünü artırmalı; "önce" sürümünün özeti sonra kabul edilmemeli. */
    @Test
    void everyWithdrawalBumpsTheVersionEvenAfterReturningToTheSameContent() {
        long id = ids.getFirst();
        String text = jdbc.queryForObject("SELECT body FROM product_reviews WHERE id = ?", String.class, id);
        for (int i = 0; i < 4; i++) {
            long before = column("content_version");
            service.update(owners.get(id), id, new ReviewInput(5, i % 2 == 0 ? null : "adresim www.ornek.com bakın", NameDisplay.MASKED));
            assertEquals(before + 1, column("content_version"));
            assertEquals(before + 1, column("summary_min_version"));
            if (i % 2 == 1) {
                moderation.reject(admin, id, RejectReason.LINK, data.seen(id));
            }
            service.update(owners.get(id), id, new ReviewInput(5, text, NameDisplay.MASKED)); // aynı içeriğe dönüş
            assertEquals(before + 2, column("content_version"));
            handler.handle(generated(new Request(data.sentRequest(product, before), before, Set.of(id))));
            assertTrue(summaries.visible(product, 8).isEmpty());
        }
    }

    @Test
    void concurrentWritersRequesterAndAnswersKeepTheInvariant() throws Exception {
        AtomicBoolean stop = new AtomicBoolean();
        ExecutorService pool = Executors.newFixedThreadPool(4);
        List<Future<Void>> running = new ArrayList<>();
        try {
            for (int w = 0; w < 2; w++) {
                int worker = w;
                running.add(pool.submit((Callable<Void>) () -> {
                    Random random = new Random(100 + worker);
                    while (!stop.get()) {
                        write(random, worker * 4 + random.nextInt(2)); // 4 yorum hep yayında
                        Thread.sleep(random.nextInt(60));
                    }
                    return null;
                }));
            }
            running.add(pool.submit((Callable<Void>) () -> {
                while (!stop.get()) {
                    requester(rabbit, Duration.ZERO).requestDue();
                    collect();
                }
                return null;
            }));
            running.add(pool.submit((Callable<Void>) () -> {
                Random random = new Random(7);
                while (!stop.get()) {
                    answer(random);
                }
                return null;
            }));
            Instant end = Instant.now().plusSeconds(20);
            int checks = 0;
            int visible = 0;
            int withGone = 0;
            while (Instant.now().isBefore(end)) {
                // Tek SQL anlık görüntüsü: özet ve yorum durumları aynı andan okunur.
                Integer bad = null;
                List<Map<String, Object>> row = jdbc.queryForList("""
                        SELECT m.request_id, (SELECT string_agg(r.id::text, ',') FROM product_reviews r
                                WHERE r.product_id = m.product_id AND (r.status <> 'PUBLISHED' OR r.body IS NULL)) AS gone
                          FROM product_review_summaries m WHERE m.product_id = ? AND NOT m.suppressed""", product);
                if (!row.isEmpty() && row.getFirst().get("gone") != null) {
                    Set<Long> used = new HashSet<>(requests.get((UUID) row.getFirst().get("request_id")).reviews());
                    for (String gone : row.getFirst().get("gone").toString().split(",")) {
                        assertFalse(used.contains(Long.parseLong(gone)), "görünen özet geri çekilen yorumu içeriyor: " + gone);
                    }
                }
                checks++;
                visible += row.size();
                withGone += !row.isEmpty() && row.getFirst().get("gone") != null ? 1 : 0;
            }
            stop.set(true);
            for (Future<Void> f : running) {
                f.get(60, TimeUnit.SECONDS);
            }
            String seen = checks + " kontrol, " + visible + " görünür, " + withGone + " çekilmiş yorumla, " + requests.size() + " istek";
            System.out.println("P13QA " + seen);
            assertTrue(visible > 50 && withGone > 20 && requests.size() > 20, seen);
            settle("eşzamanlı");
        } finally {
            stop.set(true);
            pool.shutdownNow();
        }
    }

    /** Yayın onayı gelmedi ama mesaj ulaştı: ilk isteğin geç gelen özeti kabul, kalıcı hatası zararsız. */
    @Test
    void unconfirmedButDeliveredRequestIsHandled() {
        assertEquals(0, requester(unconfirmed(), Duration.ZERO).requestDue());
        collect();
        Request first = requests.values().iterator().next();
        handler.handle(failed(first, false));
        assertEquals(1, requester(rabbit, Duration.ZERO).requestDue(), "onaysız istek yeniden gider");
        collect();
        Request second = requests.values().stream().filter(r -> !r.id().equals(first.id())).findFirst().orElseThrow();
        handler.handle(generated(second));
        assertTrue(summaries.visible(product, 8).isPresent());
    }

    /** Süresi dolup yeniden gönderilen istek: ilkinin geç gelen kalıcı hatası ikincisini kapatmaz, özeti kabul edilir. */
    @Test
    void lateAnswersToTheExpiredRequest() {
        requester(rabbit, Duration.ZERO).requestDue();
        collect();
        Request first = requests.values().iterator().next();
        jdbc.update("UPDATE product_review_stats SET summary_request_expires_at = now() - interval '1 second' WHERE product_id = ?", product);
        assertEquals(1, requester(rabbit, Duration.ZERO).requestDue());
        handler.handle(failed(first, false));
        assertEquals(0L, column("summary_answered_version"));
        handler.handle(generated(first));
        assertTrue(summaries.visible(product, 8).isPresent());
        assertEquals(0, requester(rabbit, Duration.ZERO).requestDue());
    }

    /** Yeni isteğin kimliği yazıldıktan sonra yayın düşerse eski sürümün kalıcı hatası yeni sürümü yanıtlanmış saymaz. */
    @Test
    void publishFailureAfterPendingIdNeverSwallowsTheNextVersion() {
        requester(rabbit, Duration.ZERO).requestDue();
        collect();
        Request first = requests.values().iterator().next();
        service.delete(owners.get(ids.getFirst()), ids.getFirst());
        RabbitTemplate broken = mock(RabbitTemplate.class);
        when(broken.invoke(any())).thenThrow(new AmqpIOException(new IOException("kapalı")));
        assertEquals(0, requester(broken, Duration.ZERO).requestDue());
        handler.handle(failed(first, false));
        assertEquals(1L, column("summary_answered_version"));
        assertEquals(1L, column("summary_requested_version"));
        assertEquals(1, requester(rabbit, Duration.ZERO).requestDue());
        settle("yayın hatası");
    }

    /** Tek kullanıcı 30 kez metnini çekip geri koyar: 5 dakikada en çok bir istek. */
    @Test
    void ownerCyclesSendAtMostOneRequestPerWindow() {
        long id = ids.getFirst();
        ReviewSummaryRequester real = requester(rabbit, Duration.ofMinutes(5));
        int sent = 0;
        for (int i = 0; i < 30; i++) {
            service.update(owners.get(id), id, new ReviewInput(5, null, NameDisplay.MASKED));
            sent += real.requestDue();
            service.update(owners.get(id), id, new ReviewInput(5, "Geri koyulan yorum metni " + i, NameDisplay.MASKED));
            sent += real.requestDue();
        }
        assertEquals(1, sent);
    }

    /** Sınırın yarış hâli: geri çekme, yayın ile işaret arasında olur. */
    @Test
    void withdrawalBetweenPublishAndMarkDoesNotExceedTheLimit() {
        long id = ids.getFirst();
        service.update(owners.get(id), id, new ReviewInput(5, null, NameDisplay.MASKED));
        RabbitTemplate slow = mock(RabbitTemplate.class);
        when(slow.invoke(any())).thenAnswer(call -> {
            Object result = rabbit.invoke(call.getArgument(0));
            service.delete(owners.get(ids.get(1)), ids.get(1));
            return result;
        });
        int sent = requester(slow, Duration.ofMinutes(5)).requestDue();
        sent += requester(rabbit, Duration.ofMinutes(5)).requestDue();
        assertEquals(1, sent, "ürün başına 5 dakikada bir istek");
    }

    // ------------------------------------------------ model

    private String randomStep(Random random) {
        int kind = random.nextInt(10);
        if (kind < 5) {
            return write(random, random.nextInt(ids.size()));
        }
        if (kind < 7) {
            RabbitTemplate template = switch (random.nextInt(5)) {
                case 0 -> unconfirmed();
                case 1 -> {
                    RabbitTemplate broken = mock(RabbitTemplate.class);
                    when(broken.invoke(any())).thenThrow(new AmqpIOException(new IOException("kapalı")));
                    yield broken;
                }
                case 2 -> {
                    RabbitTemplate racing = mock(RabbitTemplate.class);
                    when(racing.invoke(any())).thenAnswer(call -> {
                        Object result = rabbit.invoke(call.getArgument(0));
                        write(random, random.nextInt(ids.size()));
                        collect();
                        answer(random);
                        return result;
                    });
                    yield racing;
                }
                default -> rabbit;
            };
            int sent = requester(template, Duration.ZERO).requestDue();
            collect();
            return "istek" + sent;
        }
        if (kind == 7) {
            jdbc.update("UPDATE product_review_stats SET summary_request_expires_at = now() - interval '1 second' WHERE product_id = ?", product);
            return "süre";
        }
        return answer(random);
    }

    private String write(Random random, int index) {
        long id = ids.get(index);
        int op = random.nextInt(9);
        String name = op + ":" + index;
        try {
            switch (op) {
                case 0 -> service.update(owners.get(id), id, new ReviewInput(5, null, NameDisplay.MASKED));
                case 1 -> service.update(owners.get(id), id, new ReviewInput(4, "adresim www.ornek.com bakın", NameDisplay.MASKED));
                case 2, 3 -> service.update(owners.get(id), id,
                        new ReviewInput(5, "Güzel ürün, yeni metin " + random.nextInt(3), NameDisplay.MASKED));
                case 4, 5 -> moderation.hide(admin, id, "Uygunsuz");
                case 6 -> moderation.restore(admin, id);
                case 7 -> moderation.publish(admin, id, data.seen(id));
                default -> moderation.reject(admin, id, RejectReason.LINK, data.seen(id));
            }
            return name;
        } catch (ReviewException notAllowed) {
            return name + "x";
        }
    }

    private String answer(Random random) {
        List<Request> known = new ArrayList<>(sentOrder);
        if (known.isEmpty()) {
            return "-";
        }
        Request r = known.get(random.nextInt(known.size()));
        int kind = random.nextInt(8);
        handler.handle(kind == 0 ? failed(r, false) : kind == 1 ? failed(r, true) : generated(r));
        return (kind == 0 ? "kalıcı" : kind == 1 ? "geçici" : "özet") + r.version();
    }

    private void assertInvariant(CharSequence trace) {
        for (UUID id : jdbc.queryForList("SELECT request_id FROM product_review_summaries WHERE product_id = ? AND NOT suppressed",
                UUID.class, product)) {
            for (Long used : requests.get(id).reviews()) {
                assertEquals(1, jdbc.queryForObject("""
                        SELECT count(*) FROM product_reviews
                         WHERE id = ? AND status = 'PUBLISHED' AND body IS NOT NULL""", Integer.class, used),
                        "görünen özet yorum " + used + " içeriyor; " + trace);
            }
        }
    }

    /** Yeni içerik yazılır (kalıcı hata olabilir), istek gider, yanıtlanır: kutu açılmalı. */
    private void settle(String trace) {
        for (long id : ids) {
            for (int op : new int[]{6, 7}) {
                try {
                    if (op == 6) {
                        moderation.restore(admin, id);
                    } else {
                        moderation.publish(admin, id, data.seen(id));
                    }
                } catch (ReviewException notAllowed) {
                    // bu durumda değil
                }
            }
            try {
                service.update(owners.get(id), id, new ReviewInput(5, "Durulma metni " + UUID.randomUUID().toString().replaceAll("[0-9-]", ""), NameDisplay.MASKED));
            } catch (ReviewException notAllowed) {
                // silinmiş
            }
        }
        long current = column("content_version");
        assertEquals(1, requester(rabbit, Duration.ZERO).requestDue(), "istek gitmeli; " + trace);
        collect();
        Request last = requests.values().stream().filter(r -> r.version() == current).findFirst().orElse(null);
        assertNotNull(last, trace);
        handler.handle(generated(last));
        assertTrue(summaries.visible(product, 5).isPresent(), "kutu açılmalı; " + trace);
        assertEquals(0, requester(rabbit, Duration.ZERO).requestDue(), "yanıtlanan istek tekrarlanmaz; " + trace);
        assertNull(rabbit.receive(REQUESTS_QUEUE));
    }

    // ------------------------------------------------ yardımcılar

    private RabbitTemplate unconfirmed() {
        RabbitTemplate template = mock(RabbitTemplate.class);
        when(template.invoke(any())).thenAnswer(call -> {
            rabbit.invoke(call.getArgument(0));
            throw new AmqpIOException(new IOException("onay gelmedi"));
        });
        return template;
    }

    private ReviewSummaryRequester requester(RabbitTemplate template, Duration debounce) {
        return new ReviewSummaryRequester(namedJdbc, transactionManager, template, json, debounce, Duration.ofHours(6), 1200);
    }

    private ReviewSummaryGenerated generated(Request r) {
        return new ReviewSummaryGenerated(UUID.randomUUID().toString(), Instant.now(), null, r.id(), product, r.version(),
                CLEAN, 5, "m", Instant.now());
    }

    private ReviewSummaryFailed failed(Request r, boolean retryable) {
        return new ReviewSummaryFailed(UUID.randomUUID().toString(), Instant.now(), null, r.id(), product, r.version(),
                retryable ? "MODEL_UNAVAILABLE" : "INVALID_REQUEST", retryable, null);
    }

    private synchronized void collect() {
        Message message;
        while ((message = rabbit.receive(REQUESTS_QUEUE)) != null) {
            JsonNode body = json.readTree(message.getBody());
            JsonNode d = body.get("data");
            if (d.get("productId").asLong() == product) {
                Set<Long> used = new HashSet<>();
                d.get("reviews").forEach(r -> used.add(r.get("reviewId").asLong()));
                UUID id = UUID.fromString(body.get("messageId").asString());
                Request request = new Request(id, d.get("contentVersion").asLong(), used);
                if (requests.put(id, request) == null) {
                    sentOrder.add(request);
                }
            }
        }
    }

    private void drain() {
        while (rabbit.receive(REQUESTS_QUEUE) != null) {
            // önceki testlerden kalanlar
        }
    }

    private long column(String name) {
        return jdbc.queryForObject("SELECT " + name + " FROM product_review_stats WHERE product_id = ?", Long.class, product);
    }
}
