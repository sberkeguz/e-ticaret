"""Yapay zekâ süreci (konteynerde app.power başlatır ve durdurur): ayarları okur, modelleri yükler, sağlık uçlarını, analiz ve (açıksa) özet tüketicisini başlatır.

Özet (review-ai.summary-requests): SUMMARY_WRITER=openrouter (OPENROUTER_API_KEY) ya da claude (ANTHROPIC_API_KEY)
ise ayrı iş parçacığında dış modelle yazılır (kendi özet modelimiz hazır olana kadar). Yoksa tüketici başlamaz.
"""
import logging
import os
import signal
import threading

import torch

from . import product_type
from .analyze import Models
from .health import serve
from .rabbit import Consumer, SummaryConsumer


def main():
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(name)s: %(message)s")
    torch.set_num_threads(int(os.environ.get("OMP_NUM_THREADS", "1")))
    url = os.environ["RABBITMQ_URL"]
    state = {"consumer": None}
    serve(lambda: state["consumer"] is not None and state["consumer"].connected.is_set(),
          int(os.environ.get("HEALTH_PORT", "8083")))
    model_dir = os.environ.get("MODEL_DIR", "/models")
    consumer = Consumer(url, Models(model_dir), product_type.load(model_dir))
    state["consumer"] = consumer

    summary, writer, log = None, None, logging.getLogger(__name__)
    kind = os.environ.get("SUMMARY_WRITER", "off")
    if kind == "openrouter" and os.environ.get("OPENROUTER_API_KEY"):
        from .summarize import OpenRouterWriter
        writer = OpenRouterWriter(os.environ["OPENROUTER_API_KEY"],
                                  os.environ.get("OPENROUTER_MODEL", "meta/muse-ember-1.1:free"))
    elif kind == "claude" and os.environ.get("ANTHROPIC_API_KEY"):
        from .summarize import ClaudeWriter
        writer = ClaudeWriter(os.environ.get("CLAUDE_MODEL", "claude-sonnet-5-5"),
                              os.environ.get("CLAUDE_EFFORT", "low"))
    elif kind != "off":
        log.warning("SUMMARY_WRITER=%s ama anahtar yok ya da tür bilinmiyor; özet kapalı", kind)
    if writer:
        summary = SummaryConsumer(url, writer)
        summary_thread = threading.Thread(target=summary.run, name="ozet", daemon=True)
        summary_thread.start()
        log.info("özet yazarı açık: %s", writer.version)

    def stop(*_):
        consumer.stop.set()
        if summary:
            summary.stop.set()

    signal.signal(signal.SIGTERM, stop)
    signal.signal(signal.SIGINT, stop)
    consumer.run()
    if summary:  # SIGTERM: özet tüketicisi elindeki mesajı bitirsin (stop_grace_period 60 sn)
        summary_thread.join(timeout=50)


if __name__ == "__main__":
    main()
