"""Bekçi süreç: yapay zekâyı yönetici panelindeki butona göre açar ve kapatır (konteynerin ana süreci).

Asıl iş (modeller + tüketiciler) app.main'dir ve ayrı bir alt süreçte koşar. Kapalıyken alt süreç yoktur: model
bellekte durmaz, kuyruktan iş alınmaz. Bu modül torch yüklemez; yalnız pika kullanır.

- Site istenen durumu (açık/kapalı) birkaç saniyede bir review-ai.power-requests kuyruğuna yazar; kaybolan tek bir
  mesaj sorun olmaz. Konteyner her açılışta KAPALI başlar, sitenin ilk mesajını bekler.
- Durum STATUS_EVERY saniyede bir ve her değişimde "review.status.reported" ile bildirilir.
- Kapatmada alt sürece SIGTERM gider: elindeki mesajı bitirir, sonucu yayınlar, çıkar. STOP_TIMEOUT'ta çıkmazsa
  öldürülür; ack edilmemiş mesaj kuyruğa geri döner (mesaj kaybolmaz).
- Alt süreç kendiliğinden çıkarsa durum ERROR olur, RETRY_AFTER saniye sonra yeniden denenir.
"""
import json
import logging
import os
import signal
import subprocess
import sys
import time
import urllib.request
import uuid
from datetime import datetime, timezone

import pika

from .health import serve

log = logging.getLogger(__name__)

QUEUE = "review-ai.power-requests"
EXCHANGE = "reviews"
STATUS_KEY = "review.status.reported"
COMMAND_TYPE, STATUS_TYPE = "ReviewAiPowerRequested", "ReviewAiStatusReported"
WORKER_PORT = 8084
TICK, STATUS_EVERY, RETRY_AFTER, STOP_TIMEOUT = 1, 5, 60, 50


def wanted_from(body):
    """Komuttan istenen durumu okur; tanınmayan mesajda None (yok sayılır)."""
    try:
        c = json.loads(body.decode("utf-8"))
        on = c["data"]["on"] if c["type"] == COMMAND_TYPE and c["version"] == 1 else None
    except (UnicodeDecodeError, json.JSONDecodeError, KeyError, TypeError):
        return None
    return on if isinstance(on, bool) else None


def status_event(state, detail):
    now = datetime.now(timezone.utc).isoformat(timespec="milliseconds").replace("+00:00", "Z")
    return {"messageId": str(uuid.uuid4()), "type": STATUS_TYPE, "version": 1, "occurredAt": now,
            "data": {"state": state, "detail": detail}}


def start_worker():
    return subprocess.Popen([sys.executable, "-m", "app.main"], env={**os.environ, "HEALTH_PORT": str(WORKER_PORT)})


def worker_ready():
    try:
        with urllib.request.urlopen(f"http://127.0.0.1:{WORKER_PORT}/health/ready", timeout=2) as r:
            return r.status == 200
    except OSError:
        return False


class Worker:
    """Alt sürecin durum makinesi: OFF, STARTING, ON, STOPPING, ERROR."""

    def __init__(self, start=start_worker, ready=worker_ready, clock=time.monotonic):
        self._start, self._ready, self._clock = start, ready, clock
        self.wanted = False
        self.state, self.detail = "OFF", None
        self._proc, self._kill_at, self._retry_at = None, None, 0

    def tick(self):
        now = self._clock()
        if self._proc is not None and self._proc.poll() is not None:
            expected = self._kill_at is not None
            log.info("yapay zekâ süreci bitti (kod %s)", self._proc.returncode)
            self._proc, self._kill_at = None, None
            if expected:
                self._set("OFF")
            else:
                self._set("ERROR", "worker_exited")
                self._retry_at = now + RETRY_AFTER
        if self._kill_at is not None:  # kapanıyor: yeniden istense de önce bitmesi beklenir
            if now >= self._kill_at:
                log.warning("yapay zekâ süreci %d sn içinde kapanmadı, öldürülüyor", STOP_TIMEOUT)
                self._proc.kill()
                self._kill_at = now + STOP_TIMEOUT
        elif self._proc is not None:
            if not self.wanted:
                self._proc.terminate()
                self._kill_at = now + STOP_TIMEOUT
                self._set("STOPPING")
            else:
                self._set("ON" if self._ready() else "STARTING")
        elif not self.wanted:
            self._set("OFF")
            self._retry_at = 0
        elif now >= self._retry_at:
            self._proc = self._start()
            self._set("STARTING")

    def shutdown(self):
        """Konteyner kapanıyor: alt süreç elindeki mesajı bitirsin."""
        self.wanted = False
        if self._proc is None:
            return
        if self._kill_at is None:
            self._proc.terminate()
        try:
            self._proc.wait(timeout=STOP_TIMEOUT)
        except subprocess.TimeoutExpired:
            self._proc.kill()

    def _set(self, state, detail=None):
        if (state, detail) != (self.state, self.detail):
            log.info("durum: %s%s", state, f" ({detail})" if detail else "")
        self.state, self.detail = state, detail


class Supervisor:
    def __init__(self, url, worker):
        self.url, self.worker = url, worker
        self.stopping = False
        self.conn = self.ch = None
        self._sent, self._sent_at = None, 0

    def connected(self):
        return self.conn is not None and self.conn.is_open

    def _connect(self):
        params = pika.URLParameters(self.url)
        params.heartbeat = 60
        self.conn = pika.BlockingConnection(params)
        self.ch = self.conn.channel()
        self.ch.queue_declare(QUEUE, passive=True)
        self._sent = None
        log.info("RabbitMQ bağlandı, %s dinleniyor", QUEUE)

    def read_commands(self):
        while True:
            method, _, body = self.ch.basic_get(QUEUE, auto_ack=True)
            if method is None:
                return
            on = wanted_from(body)
            if on is None:
                log.warning("tanınmayan aç/kapat komutu yok sayıldı")
            else:
                self.worker.wanted = on

    def report(self):
        now = time.monotonic()
        current = (self.worker.state, self.worker.detail)
        if current == self._sent and now - self._sent_at < STATUS_EVERY:
            return
        event = status_event(*current)
        self.ch.basic_publish(EXCHANGE, STATUS_KEY, json.dumps(event).encode("utf-8"), pika.BasicProperties(
            content_type="application/json", message_id=event["messageId"], type=event["type"]))
        self._sent, self._sent_at = current, now

    def run(self):
        retry_at = 0
        while not self.stopping:
            try:
                if not self.connected() and time.monotonic() >= retry_at:
                    self._connect()
                if self.connected():
                    self.read_commands()
                self.worker.tick()
                if self.connected():
                    self.report()
                    self.conn.sleep(TICK)
                else:
                    time.sleep(TICK)
            except Exception as e:  # noqa: BLE001 - ad çözülemezse gaierror gelir (AMQPError değil); bekçi hiç düşmemeli
                # Bağlantı yokken yapay zekâ son istenen durumda kalır; kendi bağlantısını kendisi yeniler.
                log.warning("RabbitMQ bağlantı hatası: %s; 5 sn sonra yeniden", type(e).__name__)
                self._close()
                retry_at = time.monotonic() + 5
                time.sleep(TICK)
        self.worker.shutdown()
        self._close()

    def _close(self):
        try:
            if self.connected():
                self.conn.close()
        except Exception:  # noqa: BLE001 - kapanmış bağlantı; yenisi kurulacak
            pass
        self.conn = None


def main():
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(name)s: %(message)s")
    logging.getLogger("pika").setLevel(logging.WARNING)
    supervisor = Supervisor(os.environ["RABBITMQ_URL"], Worker())
    serve(supervisor.connected)  # ready: uykudayken de bekçi bağlıysa sağlıklı

    def stop(*_):
        supervisor.stopping = True

    signal.signal(signal.SIGTERM, stop)
    signal.signal(signal.SIGINT, stop)
    supervisor.run()


if __name__ == "__main__":
    main()
