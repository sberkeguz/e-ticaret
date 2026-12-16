package com.sarikaya.e_ticaret.review.ai;

import com.sarikaya.e_ticaret.payment.events.MessageRetries;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/**
 * backend.review-ai-events dinleyicisi (review-ai-service → backend).
 * <ul>
 *   <li>Geçersiz mesaj ({@link ReviewAiEvents#parse}: okunamayan, kuralsız, türü routing key ile çelişen) ve
 *       işleyicinin kalıcı hatası (ör. ürün yok) beklemekle düzelmez → DLQ.</li>
 *   <li>Beklenmeyen hata (ör. veritabanına ulaşılamadı) → yorum yapay zekâsı rotasının bekleme kuyruklarıyla
 *       tekrar deneme. Hata başlığına ve loga yalnız hata sınıfının adı yazılır: veritabanı hatasının metni
 *       satırın değerlerini (özet metni dahil) içerebilir.</li>
 *   <li>Error (ör. StackOverflowError) → DLQ. Yakalanmasa dinleyici kapsayıcısı kalıcı olarak durur ve mesaj
 *       kuyruğun başına dönerdi. İşleyicinin işlemi bu noktada geri alınmıştır ve yığın boşalmıştır. JVM'in
 *       kendisinin bozulduğu hatalar (VirtualMachineError: OutOfMemoryError vb.) yutulmaz; tek istisna yığın
 *       taşmasıdır.</li>
 * </ul>
 * Ortak MessageRetries message_id özelliğini loglar; UUID olmayan değer (gönderenin koyduğu metin olabilir; boş değer
 * ayrıştırmada yok sayıldığından hariç) başarısız
 * mesaj devredilmeden sabit bir değerle değiştirilir. Gövde DLQ'da aynen kalır.
 *
 * Kuyruk yoksa (yorum kurulumu çalışmamış) dinleyici missing-queues-fatal=false ile bekler; açılışı ve diğer
 * dinleyicileri etkilemez. Gövde loglanmaz.
 */
@Component
public class ReviewAiEventListener {
    private final ReviewAiEventHandler handler;
    private final ReviewAnalysisHandler analysisHandler;
    private final ProductTypeHandler productTypeHandler;
    private final QuestionCheckHandler questionHandler;
    private final MessageRetries retries;
    private final ObjectMapper json;

    public ReviewAiEventListener(ReviewAiEventHandler handler, ReviewAnalysisHandler analysisHandler,
                                 ProductTypeHandler productTypeHandler, QuestionCheckHandler questionHandler,
                                 MessageRetries retries, ObjectMapper json) {
        this.handler = handler;
        this.analysisHandler = analysisHandler;
        this.productTypeHandler = productTypeHandler;
        this.questionHandler = questionHandler;
        this.retries = retries;
        this.json = json;
    }

    @RabbitListener(id = "review-ai-events", queues = ReviewAiTopology.EVENTS_QUEUE)
    public void onMessage(Message message) {
        MessageProperties properties = message.getMessageProperties();
        try {
            // Ürün türü olayları (review.product-type.*) da aynı kuyruğa gelir.
            if (ProductTypeEvents.isProductTypeMessage(json, message.getBody(), properties.getReceivedRoutingKey())) {
                productTypeHandler.handle(ProductTypeEvents.parse(json, message.getBody(),
                        properties.getReceivedRoutingKey(), properties.getType(), properties.getMessageId()));
                return;
            }
            // Soru denetimi olayları (review.question.*) da aynı kuyruğa gelir.
            if (QuestionCheckEvents.isQuestionMessage(json, message.getBody(), properties.getReceivedRoutingKey())) {
                questionHandler.handle(QuestionCheckEvents.parse(json, message.getBody(),
                        properties.getReceivedRoutingKey(), properties.getType(), properties.getMessageId()));
                return;
            }
            // Analiz olayları (review.analysis.*, review.topics.*) aynı kuyruğa gelir; kendi okuyucusu ve işleyicisi.
            if (ReviewAnalysisEvents.isAnalysisMessage(json, message.getBody(), properties.getReceivedRoutingKey())) {
                analysisHandler.handle(ReviewAnalysisEvents.parse(json, message.getBody(),
                        properties.getReceivedRoutingKey(), properties.getType(), properties.getMessageId()));
                return;
            }
            ReviewAiEvent event = ReviewAiEvents.parse(json, message.getBody(), properties.getReceivedRoutingKey(),
                    properties.getType(), properties.getMessageId());
            handler.handle(event);
        } catch (ReviewAiEventException failure) {
            handOver(message, failure);
        } catch (RuntimeException failure) {
            ReviewAiEventException sanitized = ReviewAiEventException.retry(
                    "Yorum yapay zekâsı olayı işlenemedi: " + failure.getClass().getSimpleName());
            handOver(message, sanitized);
        } catch (Error failure) {
            if (failure instanceof VirtualMachineError && !(failure instanceof StackOverflowError)) {
                throw failure;
            }
            ReviewAiEventException sanitized = ReviewAiEventException.deadLetter(
                    "Yorum yapay zekâsı olayı işlenemedi: " + failure.getClass().getSimpleName());
            handOver(message, sanitized);
        }
    }

    private void handOver(Message message, ReviewAiEventException failure) {
        MessageProperties properties = message.getMessageProperties();
        String messageId = properties.getMessageId();
        if (messageId != null && !messageId.isBlank() && !ReviewAiEvents.isUuid(messageId)) {
            properties.setMessageId("invalid-message-id");
        }
        retries.handleFailure(message, failure, failure.retryable(), ReviewAiTopology.EVENTS_ROUTE);
    }
}
