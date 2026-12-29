"""Analiz sözleşmesi v1: gelen komutların denetimi ve giden olayların kurulması (saf fonksiyonlar, model yok).

Kurallar backend'in okuyucusuyla (ReviewAnalysisEvents.java) aynıdır; ayrıntı README "Analiz sözleşmesi".
"""
import re
import uuid
from datetime import datetime, timezone

ANALYZE_TYPE = "ReviewAnalysisRequested"
DISCOVER_TYPE = "ReviewTopicDiscoveryRequested"
ANALYZED_TYPE, ANALYZED_KEY = "ReviewAnalyzed", "review.analysis.completed"
FAILED_TYPE, FAILED_KEY = "ReviewAnalysisFailed", "review.analysis.failed"
PROPOSED_TYPE, PROPOSED_KEY = "ReviewTopicsProposed", "review.topics.proposed"
# Ürün türü (adım 15): ürün adından tür tahmini. Komut analiz kuyruğuna gelir.
PRODUCT_TYPE_TYPE = "ProductTypeRequested"
CLASSIFIED_TYPE, CLASSIFIED_KEY = "ProductTypeClassified", "review.product-type.classified"
MAX_PRODUCT_NAME = 150
# Soru denetimi: ürün sorusunda küfür modeli (kufur-berturk-v2) ve konu modeli. Komut analiz kuyruğuna gelir.
QUESTION_CHECK_TYPE = "QuestionCheckRequested"
QUESTION_CHECKED_TYPE, QUESTION_CHECKED_KEY = "QuestionChecked", "review.question.checked"
MAX_QUESTION = 500

UUID_RE = re.compile(r"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
MD5_RE = re.compile(r"[0-9a-f]{32}")
# Konu adı / anahtar sözcük / ürün türü: backend'deki LABEL deseniyle aynı.
LABEL_RE = re.compile(r"[^\W_](?:(?:[^\W_]|[ /&'.,-]){0,58}(?:[^\W_]|\.))?")
_LABEL_ALLOWED = re.compile(r"[^\w /&'.,-]|_")


class InvalidCommand(ValueError):
    """Şemaya uymayan komut: DLQ'ya gider (reject, requeue=False). Metin gelen değeri içermez."""


def now_iso():
    return datetime.now(timezone.utc).isoformat(timespec="milliseconds").replace("+00:00", "Z")


def result_id(command_id, suffix):
    """Belirleyici messageId: aynı komut iki kez işlenirse aynı sonuç kimliği (backend tekrarı tanır)."""
    return str(uuid.uuid5(uuid.NAMESPACE_URL, f"{command_id}:{suffix}"))


def _require(cond, what):
    if not cond:
        raise InvalidCommand(what)


def _pos_int(v):
    return isinstance(v, int) and not isinstance(v, bool) and v >= 1


def _product_name(d):
    """İsteğe bağlı ürün adı (konu modeli için). Eski backend göndermez: yok ya da null kabul edilir."""
    v = d.get("productName")
    return v is None or (isinstance(v, str) and len(v) <= MAX_PRODUCT_NAME)


def validate_command(body):
    """Komutu denetler; (tür, messageId, data) döner. Geçersizse InvalidCommand."""
    _require(isinstance(body, dict), "gövde nesne değil")
    t = body.get("type")
    _require(t in (ANALYZE_TYPE, DISCOVER_TYPE, PRODUCT_TYPE_TYPE, QUESTION_CHECK_TYPE), "tür bilinmiyor")
    mid = body.get("messageId")
    _require(isinstance(mid, str) and UUID_RE.fullmatch(mid), "messageId")
    _require(body.get("version") == 1 and not isinstance(body.get("version"), bool), "sürüm 1 değil")
    d = body.get("data")
    _require(isinstance(d, dict), "data yok")
    if t == ANALYZE_TYPE:
        _require(_pos_int(d.get("reviewId")) and _pos_int(d.get("productId")), "id")
        _require(isinstance(d.get("inputHash"), str) and MD5_RE.fullmatch(d["inputHash"]), "inputHash")
        _require(_pos_int(d.get("rating")) and d["rating"] <= 5, "rating")
        _require(isinstance(d.get("text"), str) and 1 <= len(d["text"]) <= 4000, "text")
        _require(_product_name(d), "productName")
        _require(isinstance(d.get("expiresAt"), str), "expiresAt")
    elif t == PRODUCT_TYPE_TYPE:
        _require(_pos_int(d.get("productId")), "productId")
        _require(isinstance(d.get("name"), str) and 1 <= len(d["name"]) <= MAX_PRODUCT_NAME, "name")
        _require(isinstance(d.get("expiresAt"), str), "expiresAt")
    elif t == QUESTION_CHECK_TYPE:
        _require(_pos_int(d.get("questionId")), "questionId")
        _require(isinstance(d.get("text"), str) and 1 <= len(d["text"]) <= MAX_QUESTION, "text")
        _require(_product_name(d), "productName")
        _require(isinstance(d.get("expiresAt"), str), "expiresAt")
    else:
        _require(_pos_int(d.get("minClusterSize")), "minClusterSize")
        _require(isinstance(d.get("existingTopics"), list)
                 and all(isinstance(x, str) for x in d["existingTopics"]), "existingTopics")
        revs = d.get("reviews")
        _require(isinstance(revs, list) and len(revs) <= 5000, "reviews")
        for r in revs:
            _require(isinstance(r, dict) and _pos_int(r.get("reviewId")) and isinstance(r.get("text"), str)
                     and (r.get("productType") is None or isinstance(r["productType"], str)), "reviews öğesi")
    return t, mid, d


def expired(expires_at, now=None):
    """expiresAt geçmişse True (yanıt verilmez). Okunamayan tarih geçersiz komuttur."""
    try:
        t = datetime.fromisoformat(expires_at.replace("Z", "+00:00"))
    except ValueError as e:
        raise InvalidCommand("expiresAt") from e
    return t <= (now or datetime.now(timezone.utc))


def envelope(command_id, type_, suffix, data):
    return {"messageId": result_id(command_id, suffix), "type": type_, "version": 1, "occurredAt": now_iso(),
            "data": data}


def analyzed(command_id, d, result, model_version):
    return envelope(command_id, ANALYZED_TYPE, "completed", {
        "reviewId": d["reviewId"], "inputHash": d["inputHash"], **result, "modelVersion": model_version})


def failed(command_id, d, reason):
    return envelope(command_id, FAILED_TYPE, "failed", {
        "reviewId": d["reviewId"], "inputHash": d["inputHash"], "reason": reason})


def proposed(command_id, proposals):
    return envelope(command_id, PROPOSED_TYPE, "proposed", {"proposals": proposals})


def clean_label(text):
    """Serbest metni LABEL desenine uydurur (izin verilmeyen karakter atılır, boşluk sadeleşir, 60 karakter)."""
    t = re.sub(r"\s+", " ", _LABEL_ALLOWED.sub(" ", text)).strip(" /&'.,-")[:60].strip(" /&'.,-")
    return t if t and LABEL_RE.fullmatch(t) else None


def classified(command_id, d, label, confidence, model_version):
    """label: modelin emin olduğu tür etiketi, emin değilse None. confidence: en yüksek olasılık."""
    return envelope(command_id, CLASSIFIED_TYPE, "classified", {
        "productId": d["productId"], "name": d["name"], "type": label, "confidence": round(float(confidence), 6),
        "modelVersion": model_version})


def question_checked(command_id, d, score, offensive, topics, model_version):
    """Soru metni olaya girmez; yalnız puan, karar ve konu kodları."""
    return envelope(command_id, QUESTION_CHECKED_TYPE, "checked", {
        "questionId": d["questionId"], "offensiveScore": round(float(score), 6), "offensive": bool(offensive),
        "topics": list(topics), "modelVersion": model_version})
