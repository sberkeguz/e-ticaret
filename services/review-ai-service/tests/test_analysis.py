"""Analiz sözleşmesi testleri: model ve RabbitMQ yok (sahte model, pika taklidi). Çalıştırma: python -m unittest"""
import json
import sys
import types
import unittest
import uuid
from datetime import datetime, timedelta, timezone

sys.modules.setdefault("pika", types.SimpleNamespace(exceptions=types.SimpleNamespace(AMQPError=Exception)))

from app import messages as m  # noqa: E402
from app.rabbit import Consumer  # noqa: E402

MID = "6f1c2a9e-3b7d-4c1e-9a55-0d2f7b8e4c10"
HASH = "0123456789abcdef0123456789abcdef"


def later(h=1):
    return (datetime.now(timezone.utc) + timedelta(hours=h)).isoformat().replace("+00:00", "Z")


def analyze_cmd(**over):
    d = {"reviewId": 7, "productId": 3, "inputHash": HASH, "rating": 5, "text": "metin", "expiresAt": later()}
    d.update(over)
    return {"messageId": MID, "type": m.ANALYZE_TYPE, "version": 1, "occurredAt": "2026-12-05T10:00:00.000Z",
            "data": d}


class FakeModels:
    version = "duygu-v2b-3y+celiski-v7+konu-v9+kufur-v2"

    def __init__(self, fail=False):
        self.fail, self.products = fail, []

    def analyze(self, rating, text, product=None):
        self.products.append(product)
        if self.fail:
            raise RuntimeError("x")
        return {"sentimentPositive": 0.2, "sentimentMismatch": rating >= 4,
                "mismatchScore": 0.9, "modelMismatch": True, "topics": ["KAL"],
                "offensiveScore": 0.97 if "salak" in text else 0.01, "offensive": "salak" in text}


def run(cmd, models=None):
    return Consumer("amqp://x", models or FakeModels()).handle(json.dumps(cmd).encode("utf-8"))


class AnalyzeTest(unittest.TestCase):
    def test_result_echoes_hash_and_has_deterministic_id(self):
        [(ev, key)] = run(analyze_cmd())
        self.assertEqual(key, "review.analysis.completed")
        self.assertEqual(ev["type"], "ReviewAnalyzed")
        self.assertEqual(ev["messageId"], str(uuid.uuid5(uuid.NAMESPACE_URL, MID + ":completed")))
        self.assertEqual(ev["data"]["inputHash"], HASH)
        self.assertEqual(ev["data"]["reviewId"], 7)
        self.assertEqual(ev["data"]["topics"], ["KAL"])
        self.assertNotIn("text", ev["data"])
        self.assertEqual((ev["data"]["offensiveScore"], ev["data"]["offensive"]), (0.01, False))

    def test_offensive_result_is_passed_through(self):
        [(ev, _)] = run(analyze_cmd(text="salak satıcı"))
        self.assertEqual((ev["data"]["offensiveScore"], ev["data"]["offensive"]), (0.97, True))

    def test_model_error_publishes_failed(self):
        [(ev, key)] = run(analyze_cmd(), FakeModels(fail=True))
        self.assertEqual((key, ev["type"], ev["data"]["reason"]), ("review.analysis.failed", "ReviewAnalysisFailed",
                                                                  "model_error"))

    def test_product_name_goes_to_model(self):
        models = FakeModels()
        run(analyze_cmd(productName="Erkek Tişört"), models)
        run(analyze_cmd(), models)  # eski backend ürün adı göndermez
        self.assertEqual(models.products, ["Erkek Tişört", None])

    def test_expired_command_gets_no_reply(self):
        self.assertEqual(run(analyze_cmd(expiresAt=later(-1))), [])

    def test_invalid_commands_are_rejected(self):
        bad = [analyze_cmd(rating=6), analyze_cmd(rating=True), analyze_cmd(inputHash=HASH + "\n"),
               analyze_cmd(text=""), analyze_cmd(reviewId=0), analyze_cmd(expiresAt="dün"),
               {**analyze_cmd(), "version": 2}, {**analyze_cmd(), "messageId": MID.upper()},
               {**analyze_cmd(), "type": "Other"}, analyze_cmd(productName=3), analyze_cmd(productName="x" * 151)]
        for cmd in bad:
            with self.subTest(cmd=cmd["data"] if cmd.get("type") == m.ANALYZE_TYPE else cmd.get("type")):
                with self.assertRaises(m.InvalidCommand):
                    run(cmd)
        with self.assertRaises(m.InvalidCommand):
            Consumer("amqp://x", FakeModels()).handle(b"\xff{")

    def test_discovery_without_clusters_sends_nothing(self):
        cmd = {"messageId": MID, "type": m.DISCOVER_TYPE, "version": 1, "occurredAt": "2026-12-05T10:00:00.000Z",
               "data": {"minClusterSize": 50, "existingTopics": ["Kalite"],
                        "reviews": [{"reviewId": 1, "productType": None, "text": "a"}]}}
        self.assertEqual(run(cmd), [])


class LabelTest(unittest.TestCase):
    def test_clean_label(self):
        self.assertEqual(m.clean_label("  ayakkabı (spor)  "), "ayakkabı spor")
        self.assertEqual(m.clean_label("Kitap."), "Kitap")
        self.assertEqual(m.clean_label("Ev & Yaşam"), "Ev & Yaşam")
        self.assertIsNone(m.clean_label("((("))
        self.assertEqual(len(m.clean_label("a" * 100)), 60)


if __name__ == "__main__":
    unittest.main()
