package com.sarikaya.e_ticaret.review.ai;

import com.sarikaya.e_ticaret.messaging.ConfirmedPublisher;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Yorum yapay zekâsı servisinin durumu ve özet yazarının aç/kapat düğmesi.
 * <p>
 * Sahip kararı 2026-12-16: "özet yazan ai hariç hepsi her zaman açık olsun, ai düğmesi sadece özet ai'ı için".
 * Servis (analiz, ürün türü, soru denetimi) bu yüzden HEP açık istenir: "açık" komutu {@link #SEND_EVERY} aralıkla
 * servise tekrar gönderilir; kaybolan tek bir mesaj ya da yeniden başlayan servis böylece kendiliğinden açılır.
 * Servis kendi durumunu bildirir ({@link ReviewAiStatusListener}); bildirim {@link #STALE_AFTER} boyunca gelmezse
 * "yanıt vermiyor" sayılır. Servis hazır değilken istek GÖNDERİLMEZ ({@link #requestsAllowed}): bekleyen yorum
 * veritabanında "analiz edilmedi" olarak durur, servis açılınca bir kez gönderilir.
 * <p>
 * Admin düğmesi yalnız özet isteklerini açar/kapatır ({@link #summaryAllowed}). Düğmenin durumu yalnız bellektedir
 * ve uygulama her açılışta KAPALI başlar. Kapatmak kuyruğa önceden girmiş özet isteklerini geri çekmez.
 * <p>
 * Gönderim kendi iş parçacığındadır (uygulamanın zamanlayıcısını ödeme işleri paylaşır). Tek sunucu varsayılır:
 * backend birden fazla kopyaya çıkarsa istenen durum ortak bir yerde tutulmalıdır.
 */
@Component
public class ReviewAiPower {
    public enum State { DISABLED, STARTING, ON, ERROR, NO_RESPONSE }

    /** Servisin bildirebileceği durumlar. */
    public enum Reported { OFF, STARTING, ON, STOPPING, ERROR }

    static final Duration SEND_EVERY = Duration.ofSeconds(5);
    static final Duration STALE_AFTER = Duration.ofSeconds(20);
    private static final long CONFIRM_TIMEOUT_MS = 5_000;
    private static final Logger log = LoggerFactory.getLogger(ReviewAiPower.class);

    private record Report(Reported state, Instant at) {
    }

    private final RabbitTemplate rabbit;
    private final ObjectMapper json;
    private final boolean enabled;
    private final Clock clock;
    private final Instant startedAt;
    private volatile boolean summaryOn;
    private volatile Report last;
    private volatile boolean sendFailing;
    private ScheduledExecutorService sender;

    @Autowired
    public ReviewAiPower(RabbitTemplate rabbit, ObjectMapper json,
                         @Value("${review-ai.power-button:false}") boolean enabled) {
        this(rabbit, json, enabled, Clock.systemUTC());
    }

    ReviewAiPower(RabbitTemplate rabbit, ObjectMapper json, boolean enabled, Clock clock) {
        this.rabbit = rabbit;
        this.json = json;
        this.enabled = enabled;
        this.clock = clock;
        this.startedAt = clock.instant();
    }

    @EventListener(ApplicationReadyEvent.class)
    synchronized void start() {
        if (enabled && sender == null) {
            sender = Executors.newSingleThreadScheduledExecutor(
                    Thread.ofPlatform().name("review-ai-power").daemon(true).factory());
            sender.scheduleWithFixedDelay(this::send, 0, SEND_EVERY.toMillis(), TimeUnit.MILLISECONDS);
        }
    }

    @PreDestroy
    synchronized void stop() {
        if (sender != null) {
            sender.shutdownNow();
        }
    }

    public boolean enabled() {
        return enabled;
    }

    /** Özet yazarı düğmesi açık mı. */
    public boolean summaryOn() {
        return summaryOn;
    }

    /** Özet yazarı düğmesini değiştirir. Servisin kendisine dokunmaz (servis hep açık istenir). */
    public void setSummary(boolean on) {
        summaryOn = on;
    }

    void reported(Reported state) {
        last = new Report(state, clock.instant());
    }

    public State state() {
        if (!enabled) {
            return State.DISABLED;
        }
        Report report = last;
        Instant now = clock.instant();
        if (report == null || report.at().plus(STALE_AFTER).isBefore(now)) {
            // Site yeni açıldıysa ilk bildirim henüz gelmemiş olabilir.
            boolean justStarted = report == null && !startedAt.plus(STALE_AFTER).isBefore(now);
            return justStarted ? State.STARTING : State.NO_RESPONSE;
        }
        return switch (report.state()) {
            case ON -> State.ON;
            case ERROR -> State.ERROR;
            case OFF, STARTING, STOPPING -> State.STARTING;
        };
    }

    /** Servise istek (analiz, ürün türü, soru) gönderilebilir mi. Düğme kurulu değilse (DISABLED): her zaman. */
    public boolean requestsAllowed() {
        State state = state();
        return state == State.DISABLED || state == State.ON;
    }

    /** Özet isteği gönderilebilir mi: servis hazır ve düğme açık. Düğme kurulu değilse (DISABLED) eski davranış. */
    public boolean summaryAllowed() {
        State state = state();
        return state == State.DISABLED || state == State.ON && summaryOn;
    }

    void send() {
        boolean on = true; // servis hep açık istenir; düğme yalnız özeti yönetir
        try {
            String id = UUID.randomUUID().toString();
            MessageProperties properties = new MessageProperties();
            properties.setMessageId(id);
            properties.setType(ReviewAiTopology.POWER_REQUESTED_TYPE);
            properties.setContentType(MessageProperties.CONTENT_TYPE_JSON);
            properties.setContentEncoding("UTF-8");
            properties.setDeliveryMode(MessageDeliveryMode.NON_PERSISTENT);
            Map<String, Object> command = Map.of("messageId", id, "type", ReviewAiTopology.POWER_REQUESTED_TYPE,
                    "version", 1, "occurredAt", clock.instant().truncatedTo(ChronoUnit.MILLIS).toString(),
                    "data", Map.of("on", on));
            ConfirmedPublisher.send(rabbit, ReviewAiTopology.EXCHANGE, ReviewAiTopology.POWER_ROUTING_KEY,
                    new Message(json.writeValueAsBytes(command), properties), CONFIRM_TIMEOUT_MS);
            sendFailing = false;
        } catch (RuntimeException failure) {
            if (!sendFailing) { // her 5 sn'de bir aynı satır yazılmasın
                log.warn("Yorum yapay zekâsı aç/kapat durumu gönderilemedi, yinelenecek: {}",
                        failure.getClass().getSimpleName());
            }
            sendFailing = true;
        }
    }
}
