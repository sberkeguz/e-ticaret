"""Ürün türü sözleşmesi testleri (adım 15): model ve RabbitMQ yok. Çalıştırma: python -m unittest"""
import json
import os
import sys
import types
import unittest
import uuid
from datetime import datetime, timedelta, timezone

sys.modules.setdefault("pika", types.SimpleNamespace(exceptions=types.SimpleNamespace(AMQPError=Exception)))

from app import messages as m  # noqa: E402
from app.rabbit import Consumer  # noqa: E402

MID = "7a2b3c4d-5e6f-4a1b-8c9d-0e1f2a3b4c5d"


def later(h=1):
    return (datetime.now(timezone.utc) + timedelta(hours=h)).isoformat().replace("+00:00", "Z")


def type_cmd(**over):
    d = {"productId": 26, "name": "Süzme Yoğurt", "expiresAt": later()}
    d.update(over)
    return {"messageId": MID, "type": m.PRODUCT_TYPE_TYPE, "version": 1, "occurredAt": "2026-12-16T03:00:00.000Z",
            "data": d}


class FakeTypes:
    version = "tur-v3"

    def __init__(self, result=("gıda", 0.995), fail=False):
        self.result, self.fail, self.names = result, fail, []

    def classify(self, name):
        if self.fail:
            raise RuntimeError("x")
        self.names.append(name)
        return self.result


def run(cmd, types_model=None):
    return Consumer("amqp://x", None, types_model).handle(json.dumps(cmd).encode("utf-8"))


class ProductTypeTest(unittest.TestCase):
    def test_confident_result_echoes_product_and_name(self):
        model = FakeTypes()
        [(ev, key)] = run(type_cmd(), model)
        self.assertEqual(key, "review.product-type.classified")
        self.assertEqual(ev["type"], "ProductTypeClassified")
        self.assertEqual(ev["messageId"], str(uuid.uuid5(uuid.NAMESPACE_URL, MID + ":classified")))
        self.assertEqual(ev["data"], {"productId": 26, "name": "Süzme Yoğurt", "type": "gıda", "confidence": 0.995,
                                      "modelVersion": "tur-v3"})
        self.assertEqual(model.names, ["Süzme Yoğurt"])

    def test_unsure_model_sends_null_type(self):
        [(ev, _)] = run(type_cmd(), FakeTypes(result=(None, 0.61)))
        self.assertIsNone(ev["data"]["type"])
        self.assertEqual(ev["data"]["confidence"], 0.61)

    def test_no_model_or_model_error_or_expired_gives_no_reply(self):
        self.assertEqual(run(type_cmd(), None), [])
        self.assertEqual(run(type_cmd(), FakeTypes(fail=True)), [])
        self.assertEqual(run(type_cmd(expiresAt=later(-1)), FakeTypes()), [])

    def test_invalid_commands_go_to_dlq(self):
        for bad in (type_cmd(productId=0), type_cmd(name=""), type_cmd(name="x" * 151), type_cmd(productId="5"),
                    {k: v for k, v in type_cmd().items() if k != "data"}):
            with self.assertRaises(m.InvalidCommand):
                run(bad, FakeTypes())


class LoadTest(unittest.TestCase):
    def test_missing_or_broken_model_returns_none(self):
        import tempfile
        from unittest import mock
        from app import product_type
        with tempfile.TemporaryDirectory() as d:
            self.assertIsNone(product_type.load(d))  # klasör yok
        for err in (OSError("tokenizer yok"), KeyError("esik"), ValueError("eşik"), json.JSONDecodeError("x", "", 0)):
            with mock.patch.object(product_type, "TypeModel", side_effect=err):
                self.assertIsNone(product_type.load("/yok"), type(err).__name__)  # bozuk kopya servisi düşürmez


@unittest.skipUnless(os.environ.get("REVIEW_AI_TEST_MODELS"), "gerçek model klasörü verilmedi")
class RealTypeModelTest(unittest.TestCase):
    """REVIEW_AI_TEST_MODELS=<içinde tur-berturk-v3 olan klasör> ile gerçek model."""

    def test_site_like_names(self):
        from app.product_type import TypeModel
        model = TypeModel(os.environ["REVIEW_AI_TEST_MODELS"])
        label, conf = model.classify("Samsung Galaxy A55 128 GB Cep Telefonu")
        self.assertEqual(label, "elektronik")
        self.assertGreaterEqual(conf, model.threshold)
        self.assertIn(model.classify("Süzme Yoğurt 750 g")[0], ("gıda", None))
