"""Konu keşfi: hiçbir açık konuya girmeyen yorumları kümeler, büyük kümeleri yeni konu olarak önerir.

Öneri admin onaylamadan müşteriye görünmez (backend PROPOSED olarak kaydeder). Ad, kümede öne çıkan sözcüklerden
kurulur; admin sonra yeniden adlandırabilir. Yorum metni loglanmaz.
"""
import logging
import re
from collections import Counter

import numpy as np
from sklearn.cluster import AgglomerativeClustering
from sklearn.feature_extraction.text import TfidfVectorizer

from .messages import clean_label

log = logging.getLogger(__name__)

MAX_PROPOSALS = 20
DISTANCE = 0.35  # kosinüs uzaklığı; küçük = daha sıkı küme
STOP = set("""ve ile bir bu da de çok ama için gibi daha en ben biz siz o şu mi mı mu mü ne çok iyi güzel
ürün ürünü ürünün aldım geldi oldu olarak olan var yok gayet tavsiye ederim teşekkürler kesinlikle
göre hemen sonra önce şey şeyi şeyler değil olur olmadı olmuş biraz her hiç tek bence kez pek zaten zate umarım
inşallah ediyorum gerek yapıyor veriyor nasıl neden şekilde gerçekten tam bile hem ise kadar fakat yine
beğendim beğendi memnun mükemmel harika süper muhteşem kötü berbat aldık aldım alın almayın
""".split())
_NAME_STOP = STOP | set("""büyük küçük kısa uzun ince kalın sert yumuşak hızlı yavaş kolay zor yeterli faydalı
kaliteli kalitesiz sağlam güzel çabuk""".split())


def _tr_lower(t):
    return t.replace("İ", "i").replace("I", "ı").lower()


def _tokens(t):
    return [w for w in re.findall(r"[^\W\d_]{3,}", _tr_lower(t)) if w not in STOP]


def _title(w):
    return (w[0].replace("i", "İ").replace("ı", "I").upper() + w[1:]) if w else w


def _taken(name, taken):
    """Aynı ad ya da aynı kökten (ilk 5 harf) bir konu zaten varsa True (ör. Kalite / Kaliteli)."""
    n = _tr_lower(name)
    return any(n == t or (len(n) >= 5 and len(t) >= 5 and n[:5] == t[:5]) for t in taken)


def propose(models, data):
    """Komut verisinden (minClusterSize, existingTopics, reviews) öneri listesi döner (boş olabilir)."""
    reviews = [r for r in data["reviews"] if r["text"].strip()]
    min_size = data["minClusterSize"]
    if len(reviews) < min_size:
        return []
    texts = [r["text"] for r in reviews]
    vec = models.embed(texts)
    labels = AgglomerativeClustering(n_clusters=None, distance_threshold=DISTANCE, metric="cosine",
                                     linkage="average").fit_predict(vec)
    sizes = Counter(labels)
    big = [c for c, n in sizes.most_common() if n >= min_size][:MAX_PROPOSALS]
    if not big:
        log.info("keşif: %d yorum, %d küme, önerilecek büyüklükte küme yok", len(texts), len(sizes))
        return []

    tfidf = TfidfVectorizer(tokenizer=_tokens, lowercase=False, token_pattern=None, ngram_range=(1, 2),
                            min_df=3, max_df=0.5)
    try:
        x = tfidf.fit_transform(texts)
    except ValueError:  # sözlük boş
        return []
    vocab = np.array(tfidf.get_feature_names_out())
    taken = {_tr_lower(t) for t in data["existingTopics"]}
    out = []
    for c in big:
        idx = np.where(labels == c)[0]
        rest = np.where(labels != c)[0]
        score = np.asarray(x[idx].mean(0)).ravel()
        if len(rest):
            score = score - np.asarray(x[rest].mean(0)).ravel()
        words = [vocab[j] for j in np.argsort(-score)[:15] if score[j] > 0]
        keywords = []
        for w in words:
            k = clean_label(w)
            if k and k not in keywords:
                keywords.append(k)
        name = next((n for n in (clean_label(_title(w)) for w in keywords if w not in _NAME_STOP)
                     if n and not _taken(n, taken)), None)
        if not name:
            continue
        taken.add(_tr_lower(name))
        types = Counter(r.get("productType") for r in (reviews[i] for i in idx) if r.get("productType"))
        product_types = [t for t in (clean_label(t) for t, n in types.most_common(3) if n >= 0.3 * len(idx)) if t]
        out.append({"name": name, "keywords": keywords[:8], "productTypes": product_types,
                    "reviewIds": [reviews[i]["reviewId"] for i in idx]})
    log.info("keşif: %d yorum, %d küme, %d öneri", len(texts), len(sizes), len(out))
    return out
