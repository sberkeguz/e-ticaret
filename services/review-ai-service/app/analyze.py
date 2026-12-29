"""Yorum analizi: duygu v2 + çelişki + konu modelleri (yalnız CPU, çıkarım).

Modeller MODEL_DIR altında (eğitim: ai-egitim/kod/*.py):
  duygu-berturk-v2b   3 sınıf (0 olumsuz, 1 olumlu, 2 karışık); softmax[1] = olumlu olasılığı.
                      Yıldıza ters olasılık (1-2 yıldız: olumlu, 4-5: olumsuz) SENTIMENT_THRESHOLD ile karşılaştırılır;
                      karışık yorum ("güzel ama kamerası kötü") ters sayılmaz.
                      3 yıldız (sahip kararı 2026-12-09): metin çok olumsuz YA DA çok olumlu ise
                      sentimentMismatch: olumsuz >= THREE_STAR_NEGATIVE ya da olumlu >= THREE_STAR_POSITIVE. Olumlu
                      eşik daha düşük, çünkü model olumluya en çok ~0.96 verir (5 yıldızların ortancası 0.91),
                      olumsuza 0.99'a kadar. Etiketli 808 üç yıldızlı yorumda 64 olumsuz + 10 olumlu (%9) işaretlenir;
                      tüm yorumlarda kuyruk ~%1.8 büyür.
  celiski-berturk-v7  2 sınıf, girdi çifti ("{y} yıldız", metin); P(çelişki) = mismatchScore,
                      MISMATCH_THRESHOLD ile karşılaştırılır.
  kufur-berturk-v2    2 sınıf (0 temiz, 1 kötü: küfür, hakaret, nefret, tehdit, cinsel); softmax[1] = offensiveScore,
                      eşik sonuc.json "esik" (valid'de kötülerin >= %95'i). Yıldızdan bağımsız, yalnız metin.
  konu-berturk-v9     çok etiketli, 43 konu (7 seyrek/zayıf konu benzerine katıldı: sonuc.json "birlestirme");
                      sıra ve konu başına eşik sonuc.json "konular" / "esik". Girdi çifti (ürün adı, metin); ürün adı
                      yoksa boş dize (eğitimde ürün adları yer yer boş bırakıldı). Eğitim: ai-egitim set3 "V9b" (v7 verisi +
                      ürüne göre anlamı değişen yorumlar + yemek siparişi yorumları = 27.293; sahip isteği 2026-12-28). Eski 1936 yorumluk testte
                      mikro F1 0.806 (v7 0.801), aynı söz / farklı ürün testinde 81/99 (v7 66/99). Ürün sorularında da konu verir.
Hepsi aynı temel modelden (dbmdz/bert-base-turkish-cased): sözlük ortak.
Kuyruk eşikleri: valid+test (4000 yorum, 128 çelişki) üzerinde yakalama >= %95 olan en küçük kuyruk
(ai-egitim/kod/gece2/esik_son.py): kuyruk %8.4, yakalama %95.3. Aynı seçim yarı-yarı bölmede
(esik_cv.py, 200 tekrar) görmediği yarıda ort. %93 yakalama, %8 kuyruk verdi.
yorum çelişki ≥ 0.65 VEYA duygu ters ≥ 0.35 ise kuyruğa düşer (kural backend'de: ikisinden biri).
Yorum metni loglanmaz.
"""
import json
import logging
from pathlib import Path

import torch
from transformers import AutoModelForSequenceClassification, AutoTokenizer

log = logging.getLogger(__name__)

MAX_LEN = 160  # eğitimle aynı
SENTIMENT = "duygu-berturk-v2b"
MISMATCH = ("celiski-berturk-v7",)
TOPIC = "konu-berturk-v9"
OFFENSIVE = "kufur-berturk-v2"
NAMES = (SENTIMENT, *MISMATCH, TOPIC, OFFENSIVE)
VERSION = "duygu-v2b-3y+celiski-v7+konu-v9+kufur-v2"
QUESTION_VERSION = "kufur-v2+konu-v9"  # soru denetimi: küfür + konu
MISMATCH_THRESHOLD = 0.65
SENTIMENT_THRESHOLD = 0.35
THREE_STAR_NEGATIVE = 0.95
THREE_STAR_POSITIVE = 0.90


class Models:
    def __init__(self, model_dir):
        root = Path(model_dir)
        missing = [n for n in NAMES if not (root / n / "model.safetensors").is_file()]
        if missing:
            raise FileNotFoundError("model klasörü eksik: " + ", ".join(missing))
        torch.set_grad_enabled(False)
        self.tok = AutoTokenizer.from_pretrained(root / SENTIMENT)  # hepsi aynı temel modelden, sözlük ortak
        self.sentiment = self._load(root / SENTIMENT)
        self.mismatch = [self._load(root / n) for n in MISMATCH]
        self.topic = self._load(root / TOPIC)
        self.offensive = self._load(root / OFFENSIVE)
        if self.offensive.config.num_labels != 2:
            raise ValueError("kötü içerik modeli 2 sınıflı olmalı (temiz/kötü)")
        self.offensive_threshold = float(json.loads((root / OFFENSIVE / "sonuc.json").read_text("utf-8"))["esik"])
        if not 0 < self.offensive_threshold < 1:
            raise ValueError("kötü içerik eşiği 0..1 arasında olmalı")
        self.mismatch_threshold = MISMATCH_THRESHOLD
        self.sentiment_threshold = SENTIMENT_THRESHOLD
        if self.sentiment.config.num_labels != 3:
            raise ValueError("duygu modeli 3 sınıflı olmalı (olumsuz/olumlu/karışık)")
        t = json.loads((root / TOPIC / "sonuc.json").read_text("utf-8"))
        self.topic_codes = list(t["konular"])
        self.topic_thresholds = [float(t["esik"][c]) for c in self.topic_codes]
        if len(self.topic_codes) != self.topic.config.num_labels:
            raise ValueError("konu modeli etiket sayısı sonuc.json ile uyuşmuyor")
        self.version = VERSION
        self.question_version = QUESTION_VERSION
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

    def _topic_enc(self, texts, product=None):
        """Konu modeli girdisi: (ürün adı, metin) çifti; ürün adı yoksa boş dize (eğitimle aynı)."""
        return self._enc(texts, [product or ""] * len(texts))

    def topics(self, text, product=None):
        """Metnin konu kodları (eşiği geçenler, sonuc.json sırasıyla)."""
        probs = self.topic(**self._topic_enc([text], product)).logits.sigmoid()[0].tolist()
        return [c for c, p, e in zip(self.topic_codes, probs, self.topic_thresholds) if p >= e]

    def analyze(self, rating, text, product=None):
        """Tek yorum. Dönen alanlar ReviewAnalyzed.data ile aynı adlardadır (reviewId/inputHash/modelVersion hariç).
        product: ürün adı (konu modeli için; yoksa None)."""
        pair = self._enc([text], [f"{rating} yıldız"])
        mismatch_score = sum(float(m(**pair).logits.softmax(-1)[0, 1]) for m in self.mismatch) / len(self.mismatch)
        plain = self._enc([text])
        p = self.sentiment(**plain).logits.softmax(-1)[0]
        positive = float(p[1])
        if rating == 3:  # orta puan: yalnız uç metin (çok olumsuz ya da çok olumlu) çelişkidir
            sentiment_mismatch = float(p[0]) >= THREE_STAR_NEGATIVE or positive >= THREE_STAR_POSITIVE
        else:
            opposite = positive if rating <= 2 else float(p[0])  # karışık (p[2]) hiçbir yöne sayılmaz
            sentiment_mismatch = opposite >= self.sentiment_threshold
        topics = self.topics(text, product)
        offensive = float(self.offensive(**plain).logits.softmax(-1)[0, 1])
        return {"sentimentPositive": round(positive, 6),
                "sentimentMismatch": bool(sentiment_mismatch),
                "mismatchScore": round(mismatch_score, 6),
                "modelMismatch": mismatch_score >= self.mismatch_threshold,
                "topics": topics,
                "offensiveScore": round(offensive, 6),
                "offensive": offensive >= self.offensive_threshold}

    def offensive_score(self, text):
        """Yalnız küfür modeli (ürün sorusu için): (offensiveScore, offensive). Metin loglanmaz."""
        score = float(self.offensive(**self._enc([text])).logits.softmax(-1)[0, 1])
        return score, score >= self.offensive_threshold

    def embed(self, texts, batch=32):
        """Konu modelinin gövdesinden ortalama havuzlanmış, birim uzunluklu vektörler (konu keşfi için).

        Metinler uzunluğa göre sıralanıp paketlenir: bir pakette herkes en uzun metnin boyuna doldurulduğu için
        karışık sıra 1 çekirdekte 2000 yorumda ~14 dk sürüyordu (RabbitMQ heartbeat 600 sn'yi aşar); sıralı ~1,5 dk.
        Dönen satırlar girdi sırasındadır.
        """
        if not texts:
            return None
        base = self.topic.base_model
        order = sorted(range(len(texts)), key=lambda i: len(texts[i]))
        out = []
        for i in range(0, len(order), batch):
            e = self._topic_enc([texts[j] for j in order[i:i + batch]])  # ürünsüz çift
            h = base(**e).last_hidden_state
            m = e["attention_mask"].unsqueeze(-1).to(h.dtype)
            v = (h * m).sum(1) / m.sum(1).clamp(min=1)
            out.append(torch.nn.functional.normalize(v, dim=-1))
        sorted_vec = torch.cat(out)
        result = torch.empty_like(sorted_vec)
        result[torch.tensor(order)] = sorted_vec
        return result.numpy()
