"""Giriş noktası: ayarları okur, modelleri yükler, sağlık uçlarını ve analiz tüketicisini başlatır.

Özet (review-ai.summary-requests) tüketicisi burada yok: summarize.py'yi sahip yazar ve buraya ekler.
"""
import logging
import os
import signal

import torch

from .analyze import Models
from .health import serve
from .rabbit import Consumer


def main():
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(name)s: %(message)s")
    torch.set_num_threads(int(os.environ.get("OMP_NUM_THREADS", "1")))
    url = os.environ["RABBITMQ_URL"]
    state = {"consumer": None}
    serve(lambda: state["consumer"] is not None and state["consumer"].connected.is_set())
    consumer = Consumer(url, Models(os.environ.get("MODEL_DIR", "/models")))
    state["consumer"] = consumer

    def stop(*_):
        consumer.stop.set()

    signal.signal(signal.SIGTERM, stop)
    signal.signal(signal.SIGINT, stop)
    consumer.run()


if __name__ == "__main__":
    main()
