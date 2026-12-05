"""Yorum analizi: duygu v1 + çelişki + konu modelleri (yalnız CPU, çıkarım).

Modeller MODEL_DIR altında (eğitim: ai-egitim/kod/*.py):
  duygu-berturk-v1   2 sınıf, softmax[1] = olumlu olasılığı
  celiski-berturk-v3 2 sınıf, girdi çifti ("{y} yıldız", metin); eşik sonuc.json "esik"
  konu-berturk-v2    çok etiketli; sıra ve konu başına eşik sonuc.json "konular" / "esik"
Yorum metni loglanmaz.
"""
import json
import logging
from pathlib import Path

import torch
from transformers import AutoModelForSequenceClassification, AutoTokenizer

log = logging.getLogger(__name__)

MAX_LEN = 160  # eğitimle aynı
NAMES = ("duygu-berturk-v1", "celiski-berturk-v3", "konu-berturk-v2")


class Models:
    def __init__(self, model_dir):
        root = Path(model_dir)
        missing = [n for n in NAMES if not (root / n / "model.safetensors").is_file()]
        if missing:
            raise FileNotFoundError("model klasörü eksik: " + ", ".join(missing))
        torch.set_grad_enabled(False)
        self.tok = AutoTokenizer.from_pretrained(root / NAMES[0])
        self.sentiment = self._load(root / NAMES[0])
        self.mismatch = self._load(root / NAMES[1])
        self.topic = self._load(root / NAMES[2])
        self.mismatch_threshold = float(json.loads((root / NAMES[1] / "sonuc.json").read_text("utf-8"))["esik"])
        t = json.loads((root / NAMES[2] / "sonuc.json").read_text("utf-8"))
        self.topic_codes = list(t["konular"])
        self.topic_thresholds = [float(t["esik"][c]) for c in self.topic_codes]
        if len(self.topic_codes) != self.topic.config.num_labels:
            raise ValueError("konu modeli etiket sayısı sonuc.json ile uyuşmuyor")
        self.version = "duygu-v1+celiski-v3+konu-v2"
        log.info("modeller yüklendi (konu sayısı %d, çelişki eşiği %.2f)", len(self.topic_codes),
                 self.mismatch_threshold)

    @staticmethod
    def _load(path):
        m = AutoModelForSequenceClassification.from_pretrained(path, use_safetensors=True)
        m.eval()
        return m

    def _enc(self, texts, prefixes=None):
        if prefixes is None:
            return self.tok(texts, truncation=True, max_length=MAX_LEN, padding=True, return_tensors="pt")
        return self.tok(prefixes, texts, truncation="only_second", max_length=MAX_LEN, padding=True,
                        return_tensors="pt")

    def analyze(self, rating, text):
        """Tek yorum. Dönen alanlar ReviewAnalyzed.data ile aynı adlardadır (reviewId/inputHash/modelVersion hariç)."""
        mismatch_score = float(self.mismatch(**self._enc([text], [f"{rating} yıldız"])).logits.softmax(-1)[0, 1])
        plain = self._enc([text])
        if rating == 3:
            positive, sentiment_mismatch = None, False  # 3 yıldızda duygu modeli karar vermez
        else:
            positive = float(self.sentiment(**plain).logits.softmax(-1)[0, 1])
            sentiment_mismatch = (rating <= 2 and positive >= 0.5) or (rating >= 4 and positive < 0.5)
        probs = self.topic(**plain).logits.sigmoid()[0].tolist()
        topics = [c for c, p, e in zip(self.topic_codes, probs, self.topic_thresholds) if p >= e]
        return {"sentimentPositive": None if positive is None else round(positive, 6),
                "sentimentMismatch": bool(sentiment_mismatch),
                "mismatchScore": round(mismatch_score, 6),
                "modelMismatch": mismatch_score >= self.mismatch_threshold,
                "topics": topics}

    def embed(self, texts, batch=32):
        """Konu modelinin gövdesinden ortalama havuzlanmış, birim uzunluklu vektörler (konu keşfi için)."""
        base = self.topic.base_model
        out = []
        for i in range(0, len(texts), batch):
            e = self._enc(texts[i:i + batch])
            h = base(**e).last_hidden_state
            m = e["attention_mask"].unsqueeze(-1).to(h.dtype)
            v = (h * m).sum(1) / m.sum(1).clamp(min=1)
            out.append(torch.nn.functional.normalize(v, dim=-1))
        return torch.cat(out).numpy() if out else None
