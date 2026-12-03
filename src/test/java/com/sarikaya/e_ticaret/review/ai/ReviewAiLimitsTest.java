package com.sarikaya.e_ticaret.review.ai;

import com.sarikaya.e_ticaret.IntegrationTest;
import com.sarikaya.e_ticaret.review.ReviewTestData;
import com.sarikaya.e_ticaret.review.entity.NameDisplay;
import com.sarikaya.e_ticaret.review.service.ReviewInput;
import com.sarikaya.e_ticaret.review.service.ReviewModeration;
import com.sarikaya.e_ticaret.review.service.ReviewService;
import com.sarikaya.e_ticaret.review.service.ReviewStatsService;
import com.sarikaya.e_ticaret.user.entity.User;
import com.sarikaya.e_ticaret.user.repository.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.amqp.AmqpIOException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Özet isteği sınırları (bekleme üst sınırı, 5 dk sınırı) ve yalnız gönderilmiş isteğin özetinin kabulü. */
@IntegrationTest
class ReviewAiLimitsTest {
    private static final String QUEUE = "review-ai.summary-requests";
    private static final String CLEAN = "Müşteriler ürünün tazeliğini ve paketlemesini övüyor.";
    private static final String BAD = "Daha fazlası için www.ornek-site.com adresine bakın.";

    @Autowired private JdbcTemplate jdbc;
    @Autowired private NamedParameterJdbcTemplate named;
    @Autowired private PlatformTransactionManager tx;
    @Autowired private RabbitTemplate rabbit;
    @Autowired private ObjectMapper json;
    @Autowired private ReviewAiEventHandler handler;
    @Autowired private ReviewSummaries summaries;
    @Autowired private ReviewStatsService stats;
    @Autowired private ReviewService service;
    @Autowired private ReviewModeration moderation;
    @Autowired private UserRepository users;

    private ReviewTestData data;
    private long product;
    private final List<Long> ids = new ArrayList<>();
    private final List<User> owners = new ArrayList<>();
    private User admin;

    @BeforeEach
    void setUp() {
        data = new ReviewTestData(jdbc);
        product = data.product();
        admin = users.findById(data.user("Yönetici", "Kişi", "ADMIN")).orElseThrow();
        for (int i = 0; i < 7; i++) {
            User owner = users.findById(data.user("Yazan", "Kişi")).orElseThrow();
            owners.add(owner);
            ids.add(data.review(product, owner.getId(), 5, "Güzel ürün, tavsiye ederim " + i, "PUBLISHED"));
        }
        new TransactionTemplate(tx).executeWithoutResult(s -> {
            stats.lockStats(product);
            stats.recompute(product);
        });
        drain();
    }

    @AfterEach
    void tearDown() {
        data.cleanup();
        drain();
    }

    // ---- D1: bekleme üst sınırı

    @Test
    void constantChangesCannotPostponeTheRequestBeyondOneHour() {
        ReviewSummaryRequester real = requester(rabbit, Duration.ofMinutes(5));
        edit(0, "Yeni metin, birinci düzenleme");
        assertEquals(0, real.requestDue(), "ilk dakikalarda bekleme süresi geçerli");
        age("content_pending_since", "59 minutes");
        edit(0, "Yeni metin, ikinci düzenleme");
        assertEquals(0, real.requestDue(), "bir saat dolmadı");
        age("content_pending_since", "2 minutes");
        edit(0, "Yeni metin, üçüncü düzenleme");
        assertEquals(1, real.requestDue(), "bir saat doldu: son değişiklik yeni olsa da istek gider");
        edit(0, "Yeni metin, dördüncü düzenleme");
        assertEquals(0, real.requestDue(), "istekten sonra süre baştan başlar");
    }

    @Test
    void theMaximumWaitNeverBreaksTheFiveMinuteLimit() {
        ReviewSummaryRequester real = requester(rabbit, Duration.ofMinutes(5));
        age("content_pending_since", "2 hours");
        assertEquals(1, real.requestDue());
        edit(0, "Yeni metin, birinci düzenleme");
        age("content_pending_since", "2 hours"); // en kötü hâl: eski an kalmış
        assertEquals(0, real.requestDue(), "son istekten bu yana 5 dk geçmedi");
        age("summary_requested_at", "6 minutes");
        age("summary_pending_at", "6 minutes");
        assertEquals(1, real.requestDue());
    }

    // ---- kapalıyken biriken iş

    @Test
    void pendingProductsAreSentWhenTurnedOnLater() {
        data.sentRequest(product, 1);
        handler.handle(generated(data.sentRequest(product, 1), 1, CLEAN));
        edit(0, "Kapalıyken yazılan metin"); // istek gönderen tur yok
        age("content_changed_at", "3 days");
        age("content_pending_since", "3 days");
        assertTrue(summaries.visible(product, 7).isPresent(), "kapalıyken saklanan geçerli özet görünür");
        assertEquals(1, requester(rabbit, Duration.ofMinutes(5)).requestDue());
    }

    // ---- D3: özet gerçekten gönderilen istekle eşleşmeli

    @Test
    void summaryOfANeverSentRequestIsIgnored() {
        requester(rabbit, Duration.ZERO).requestDue();
        handler.handle(generated(UUID.randomUUID(), 1, CLEAN));
        assertNothingAccepted();
    }

    @Test
    void summaryWithAnotherVersionThanItsRequestIsIgnored() {
        UUID first = send();
        edit(0, "Yeni içerik, ikinci sürüm");
        handler.handle(generated(first, 2, CLEAN));
        assertNothingAccepted();
    }

    @Test
    void summaryWithAnotherProductsRequestIsIgnored() {
        long other = data.product();
        new TransactionTemplate(tx).executeWithoutResult(s -> stats.lockStats(other));
        handler.handle(generated(data.sentRequest(other, 1), 1, CLEAN));
        assertNothingAccepted();
    }

    @Test
    void summaryArrivingBeforeTheMarkIsAccepted() {
        RabbitTemplate fast = mock(RabbitTemplate.class);
        when(fast.invoke(any())).thenAnswer(call -> {
            Object result = rabbit.invoke(call.getArgument(0));
            handler.handle(generated(sentId(), 1, CLEAN));
            return result;
        });
        assertEquals(1, requester(fast, Duration.ZERO).requestDue());
        assertTrue(summaries.visible(product, 7).isPresent());
    }

    /** Süresi dolup yeniden gönderilen istek: içerik aynı olduğu için ilkinin geç yanıtı da kabul edilir. */
    @Test
    void lateAnswerOfAnExpiredAndResentRequestIsAccepted() {
        UUID first = send();
        jdbc.update("UPDATE product_review_stats SET summary_request_expires_at = now() - interval '1 second' WHERE product_id = ?", product);
        send();
        handler.handle(generated(first, 1, CLEAN));
        assertTrue(summaries.visible(product, 7).isPresent());
    }

    @Test
    void oldRequestRowsAreDeleted() {
        UUID first = send();
        jdbc.update("UPDATE review_summary_requests SET sent_at = now() - interval '25 hours' WHERE request_id = ?", first);
        edit(0, "Yeni içerik, ikinci sürüm");
        send();
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM review_summary_requests WHERE product_id = ?", Integer.class, product));
    }

    // ---- 9: aynı sürümün filtreye takılan ikinci özeti

    @Test
    void badSecondAnswerDoesNotReplaceTheVisibleSummary() {
        UUID id = data.sentRequest(product, 1);
        handler.handle(generated(id, 1, CLEAN));
        handler.handle(generated(data.sentRequest(product, 1), 1, BAD));
        assertEquals(CLEAN, summaries.visible(product, 7).orElseThrow().text());
        assertEquals(1L, column("summary_answered_version"));
    }

    @Test
    void badAnswerOfANewerVersionStillClosesTheBox() {
        handler.handle(generated(data.sentRequest(product, 1), 1, CLEAN));
        edit(0, "Yeni içerik, ikinci sürüm");
        handler.handle(generated(data.sentRequest(product, 2), 2, BAD));
        assertTrue(summaries.visible(product, 7).isEmpty());
    }

    @Test
    void goodSecondAnswerReplacesAHiddenBadOne() {
        handler.handle(generated(data.sentRequest(product, 1), 1, BAD));
        handler.handle(generated(data.sentRequest(product, 1), 1, CLEAN));
        assertTrue(summaries.visible(product, 7).isPresent());
    }

    // ---- H6: geri çekme istekle yarışır

    @Test
    void withdrawalBetweenSnapshotAndPendingMarkSendsTheWithdrawnTextToNobody() {
        NamedParameterJdbcTemplate racing = Mockito.spy(named);
        Mockito.doAnswer(call -> {
            Object rows = call.callRealMethod();
            Thread other = new Thread(() -> service.delete(owners.get(1), ids.get(1)));
            other.start();
            other.join();
            return rows;
        }).when(racing).query(contains("FROM product_reviews r"), any(SqlParameterSource.class), Mockito.<RowMapper<Object>>any());
        ReviewSummaryRequester first = new ReviewSummaryRequester(racing, tx, rabbit, json, Duration.ZERO, Duration.ofHours(6), 1200);
        assertEquals(0, first.requestDue(), "anlık görüntü eskidi: gönderilmez");
        Integer waiting = rabbit.execute(ch -> ch.queueDeclarePassive(QUEUE).getMessageCount());
        assertEquals(0, waiting);
        assertEquals(1, requester(rabbit, Duration.ofMinutes(5)).requestDue(), "güncel içerik hemen gider");
    }

    /** Admin gizlemesi sınıra girmez: yayın sırasında gizlense de yeni istek hemen gider. */
    @Test
    void adminHideDuringPublishIsStillUrgent() {
        RabbitTemplate slow = mock(RabbitTemplate.class);
        when(slow.invoke(any())).thenAnswer(call -> {
            Object result = rabbit.invoke(call.getArgument(0));
            moderation.hide(admin, ids.get(1), "Uygunsuz");
            return result;
        });
        assertEquals(1, requester(slow, Duration.ZERO).requestDue());
        assertEquals(1, requester(rabbit, Duration.ofMinutes(5)).requestDue());
    }

    /** Geri çekmenin kutuyu kapatması sınırdan bağımsızdır. */
    @Test
    void withdrawalDuringPublishStillRejectsTheOldSummary() {
        RabbitTemplate slow = mock(RabbitTemplate.class);
        when(slow.invoke(any())).thenAnswer(call -> {
            Object result = rabbit.invoke(call.getArgument(0));
            service.delete(owners.get(1), ids.get(1));
            return result;
        });
        requester(slow, Duration.ZERO).requestDue();
        handler.handle(generated(sentId(), 1, CLEAN));
        assertTrue(summaries.visible(product, 7).isEmpty());
    }

    @Test
    void failedPublishKeepsTheUrgency() {
        moderation.hide(admin, ids.get(1), "Uygunsuz");
        RabbitTemplate broken = mock(RabbitTemplate.class);
        when(broken.invoke(any())).thenThrow(new AmqpIOException(new IOException("kapalı")));
        assertEquals(0, requester(broken, Duration.ofMinutes(5)).requestDue());
        assertEquals(1, requester(rabbit, Duration.ofMinutes(5)).requestDue());
    }

    // ---- yardımcılar

    private void edit(int index, String text) {
        service.update(owners.get(index), ids.get(index), new ReviewInput(5, text, NameDisplay.MASKED));
    }

    private void age(String column, String interval) {
        jdbc.update("UPDATE product_review_stats SET " + column + " = " + column + " - interval '" + interval
                + "' WHERE product_id = ?", product);
    }

    private UUID send() {
        assertEquals(1, requester(rabbit, Duration.ZERO).requestDue());
        return sentId();
    }

    /** Kuyruktaki isteğin kimliği. */
    private UUID sentId() {
        Message message = rabbit.receive(QUEUE, 2000);
        JsonNode body = json.readTree(message.getBody());
        return UUID.fromString(body.get("messageId").asString());
    }

    private void assertNothingAccepted() {
        assertFalse(summaries.visible(product, 7).isPresent());
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM product_review_summaries WHERE product_id = ?", Integer.class, product));
        assertEquals(0L, column("summary_answered_version"));
    }

    private ReviewSummaryRequester requester(RabbitTemplate template, Duration debounce) {
        return new ReviewSummaryRequester(named, tx, template, json, debounce, Duration.ofHours(6), 1200);
    }

    private ReviewSummaryGenerated generated(UUID requestId, long version, String text) {
        return new ReviewSummaryGenerated(UUID.randomUUID().toString(), Instant.now(), null, requestId, product, version,
                text, 5, "m", Instant.now());
    }

    private long column(String name) {
        return jdbc.queryForObject("SELECT " + name + " FROM product_review_stats WHERE product_id = ?", Long.class, product).longValue();
    }

    private void drain() {
        while (rabbit.receive(QUEUE) != null) {
            // kalanlar
        }
    }
}
