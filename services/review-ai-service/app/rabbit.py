"""review-ai.analysis-requests tüketicisi (pika, prefetch=1, elle ack, publisher confirm).

Kurallar (README "Servisin uyması gerekenler"):
- Sonuç yayınlanıp onayı alındıktan sonra komut ack edilir.
- Geçersiz komut → reject(requeue=False) → DLQ.
- expiresAt geçmişse yanıt yok, ack.
- Model hatası → ReviewAnalysisFailed yayınlanır, ack. (Keşifte hata: yanıt yok, ack; ertesi gün yeniden denenir.)
Servis hiçbir şey tanımlamaz; açılışta yalnız pasif kontrol yapar. Yorum metni loglanmaz.
"""
import json
import logging
import threading

import pika

from . import messages as m
from . import summarize
from .discover import propose

log = logging.getLogger(__name__)


QUEUE = "review-ai.analysis-requests"
EXCHANGE = "reviews"


class Consumer:
    queue = QUEUE

    def __init__(self, url, models, types=None):
        self.url, self.models, self.types = url, models, types
        self.stop = threading.Event()
        self.connected = threading.Event()
        self.conn = self.ch = None

    def _connect(self):
        params = pika.URLParameters(self.url)
        params.heartbeat = 600  # keşif birkaç dakika sürebilir
        params.blocked_connection_timeout = 300
        self.conn = pika.BlockingConnection(params)
        self.ch = self.conn.channel()
        self.ch.queue_declare(self.queue, passive=True)
        self.ch.exchange_declare(EXCHANGE, passive=True)
        self.ch.confirm_delivery()
        self.ch.basic_qos(prefetch_count=1)
        self.connected.set()
        log.info("RabbitMQ bağlandı, %s dinleniyor", self.queue)

    def _publish(self, event, routing_key):
        self.ch.basic_publish(EXCHANGE, routing_key, json.dumps(event, ensure_ascii=False).encode("utf-8"),
                              pika.BasicProperties(content_type="application/json", delivery_mode=2,
                                                   message_id=event["messageId"], type=event["type"]))

    def handle(self, body):
        """Bir komutu işler; yayınlanacak (olay, routing key) listesi döner. Geçersizse InvalidCommand."""
        try:
            parsed = json.loads(body.decode("utf-8"))
        except (UnicodeDecodeError, json.JSONDecodeError) as e:
            raise m.InvalidCommand("JSON değil") from e
        kind, mid, d = m.validate_command(parsed)
        if kind == m.ANALYZE_TYPE:
            if m.expired(d["expiresAt"]):
                log.info("süresi geçmiş analiz komutu atlandı (yorum %d)", d["reviewId"])
                return []
            try:
                result = self.models.analyze(d["rating"], d["text"], d.get("productName"))
            except Exception as e:  # noqa: BLE001 - model hatası olaydır, süreç düşmez
                log.warning("analiz hatası (yorum %d): %s", d["reviewId"], type(e).__name__)
                return [(m.failed(mid, d, "model_error"), m.FAILED_KEY)]
            return [(m.analyzed(mid, d, result, self.models.version), m.ANALYZED_KEY)]
        if kind == m.PRODUCT_TYPE_TYPE:
            if m.expired(d["expiresAt"]):
                return []
            if self.types is None:  # model kurulu değil: yanıt yok, backend süre dolunca yeniden sorar
                return []
            try:
                label, confidence = self.types.classify(d["name"])
            except Exception as e:  # noqa: BLE001 - model hatası süreci düşürmez; backend yeniden sorar
                log.warning("ürün türü hatası (ürün %d): %s", d["productId"], type(e).__name__)
                return []
            return [(m.classified(mid, d, label, confidence, self.types.version), m.CLASSIFIED_KEY)]
        if kind == m.QUESTION_CHECK_TYPE:
            if m.expired(d["expiresAt"]):
                return []
            try:
                score, offensive = self.models.offensive_score(d["text"])
                topics = self.models.topics(d["text"], d.get("productName"))
            except Exception as e:  # noqa: BLE001 - model hatası süreci düşürmez; backend yeniden sorar
                log.warning("soru denetimi hatası (soru %d): %s", d["questionId"], type(e).__name__)
                return []
            return [(m.question_checked(mid, d, score, offensive, topics, self.models.question_version),
                     m.QUESTION_CHECKED_KEY)]
        try:
            proposals = propose(self.models, d)
        except Exception as e:  # noqa: BLE001
            log.warning("konu keşfi hatası: %s", type(e).__name__)
            return []
        return [(m.proposed(mid, proposals), m.PROPOSED_KEY)] if proposals else []

    def _on_message(self, ch, method, _props, body):
        try:
            out = self.handle(body)
        except m.InvalidCommand as e:
            log.warning("geçersiz komut DLQ'ya: %s", e)
            ch.basic_reject(method.delivery_tag, requeue=False)
            return
        for event, key in out:
            self._publish(event, key)  # onay gelmezse istisna: ack yok, bağlantı yenilenir, komut geri döner
        ch.basic_ack(method.delivery_tag)

    def run(self):
        """Bağlantı koparsa bekleyip yeniden dener; stop kurulunca elindeki mesajı bitirip döner."""
        while not self.stop.is_set():
            try:
                self._connect()
                for method, props, body in self.ch.consume(self.queue, inactivity_timeout=1):
                    if self.stop.is_set():
                        break
                    if method is not None:
                        self._on_message(self.ch, method, props, body)
                self.ch.cancel()
            except pika.exceptions.AMQPError as e:
                log.warning("RabbitMQ bağlantı hatası: %s; 5 sn sonra yeniden", type(e).__name__)
            except Exception as e:  # noqa: BLE001 - beklenmeyen hata thread'i öldürmesin; mesaj ack'siz geri döner
                log.error("tüketici hatası (%s): %s; 5 sn sonra yeniden", self.queue, type(e).__name__)
            finally:
                self.connected.clear()
                try:
                    if self.conn and self.conn.is_open:
                        self.conn.close()
                except pika.exceptions.AMQPError:
                    pass
            self.stop.wait(5)


class SummaryConsumer(Consumer):
    """review-ai.summary-requests tüketicisi: özeti writer (OpenRouter ya da Claude) yazar. Kurallar yukarıdakiyle aynı."""
    queue = "review-ai.summary-requests"

    def __init__(self, url, writer):
        super().__init__(url, None)
        self.writer = writer

    def handle(self, body):
        try:
            parsed = json.loads(body.decode("utf-8"))
        except (UnicodeDecodeError, json.JSONDecodeError) as e:
            raise m.InvalidCommand("JSON değil") from e
        return summarize.handle(parsed, self.writer)
