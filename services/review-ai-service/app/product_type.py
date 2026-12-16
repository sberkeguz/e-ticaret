"""Ürün türü modeli (adım 15): ürün adından 15 türden birini tahmin eder (yalnız CPU, çıkarım).

Model MODEL_DIR/tur-berturk-v3 (eğitim: ai-egitim/kod/tur_egit.py): tek etiketli sınıflandırıcı, girdi ürün adı
(en çok 48 token, eğitimle aynı). esik.json "esik": en yüksek olasılık bu eşiğin altındaysa model emin değildir,
tür boş döner (test setinde emin olduğu %89'da doğruluk %98). Ürün adı loglanmaz.
"""
import json
import logging
from pathlib import Path

import torch
from transformers import AutoModelForSequenceClassification, AutoTokenizer

log = logging.getLogger(__name__)

NAME = "tur-berturk-v3"
VERSION = "tur-v3"
MAX_LEN = 48


class TypeModel:
    def __init__(self, model_dir):
        path = Path(model_dir) / NAME
        if not (path / "model.safetensors").is_file():
            raise FileNotFoundError("ürün türü modeli yok: " + NAME)
        torch.set_grad_enabled(False)
        self.tok = AutoTokenizer.from_pretrained(path)
        self.model = AutoModelForSequenceClassification.from_pretrained(path, use_safetensors=True)
        self.model.eval()
        self.threshold = float(json.loads((path / "esik.json").read_text("utf-8"))["esik"])
        if not 0 < self.threshold < 1:
            raise ValueError("ürün türü eşiği 0..1 arasında olmalı")
        self.labels = [self.model.config.id2label[i] for i in range(self.model.config.num_labels)]
        self.version = VERSION
        log.info("ürün türü modeli yüklendi (%d tür, eşik %.2f)", len(self.labels), self.threshold)

    def classify(self, name):
        """(etiket ya da None, en yüksek olasılık)."""
        enc = self.tok([name], truncation=True, max_length=MAX_LEN, return_tensors="pt")
        probs = torch.softmax(self.model(**enc).logits, dim=-1)[0]
        best = int(torch.argmax(probs))
        confidence = float(probs[best])
        return (self.labels[best] if confidence >= self.threshold else None), confidence


def load(model_dir):
    """Model yoksa None (servis analizle çalışmaya devam eder; tür istekleri yanıtsız kalır, backend yeniden sorar)."""
    try:
        return TypeModel(model_dir)
    except FileNotFoundError:
        log.warning("ürün türü modeli bulunamadı; tür istekleri yanıtlanmayacak")
        return None
    except Exception as e:  # bozuk/eksik kopya servisi (analiz, küfür) düşürmesin
        log.warning("ürün türü modeli yüklenemedi (%s); tür istekleri yanıtlanmayacak", type(e).__name__)
        return None
