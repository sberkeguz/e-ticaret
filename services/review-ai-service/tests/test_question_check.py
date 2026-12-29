"""Soru denetimi sözleşmesi testleri: model ve RabbitMQ yok. Çalıştırma: python -m unittest"""
import json
import sys
import types
import unittest
import uuid
from datetime import datetime, timedelta, timezone

sys.modules.setdefault("pika", types.SimpleNamespace(exceptions=types.SimpleNamespace(AMQPError=Exception)))

from app import messages as m  # noqa: E402
from app.rabbit import Consumer  # noqa: E402

MID = "3c2b1a0f-5e6f-4a1b-8c9d-0e1f2a3b4c5d"


def later(h=1):
    return (datetime.now(timezone.utc) + timedelta(hours=h)).isoformat().replace("+00:00", "Z")


def check_cmd(**over):
    d = {"questionId": 7, "text": "Bu ürün kaç gramdır?", "expiresAt": later()}
    d.update(over)
    return {"messageId": MID, "type": m.QUESTION_CHECK_TYPE, "version": 1, "occurredAt": "2026-12-16T03:00:00.000Z",
            "data": d}


class FakeModels:
    question_version = "kufur-v2+konu-v9"

    def __init__(self, fail=False):
        self.fail, self.texts, self.products = fail, [], []

    def topics(self, text, product=None):
        self.products.append(product)
        return ["BED"] if "beden" in text else []

    def offensive_score(self, text):
        if self.fail:
            raise RuntimeError("x")
        self.texts.append(text)
        return (0.993, True) if "salak" in text else (0.004, False)


def run(cmd, models):
    return Consumer("amqp://x", models).handle(json.dumps(cmd).encode("utf-8"))


class QuestionCheckTest(unittest.TestCase):
    def test_clean_and_offensive_questions(self):
        [(ev, key)] = run(check_cmd(), FakeModels())
        self.assertEqual(key, "review.question.checked")
        self.assertEqual(ev["type"], "QuestionChecked")
        self.assertEqual(ev["messageId"], str(uuid.uuid5(uuid.NAMESPACE_URL, MID + ":checked")))
        self.assertEqual(ev["data"], {"questionId": 7, "offensiveScore": 0.004, "offensive": False,
                                      "topics": [], "modelVersion": "kufur-v2+konu-v9"})
        [(ev, _)] = run(check_cmd(text="salak satıcı cevap ver"), FakeModels())
        self.assertEqual((ev["data"]["offensiveScore"], ev["data"]["offensive"]), (0.993, True))
        self.assertNotIn("text", ev["data"])  # metin geri gönderilmez

    def test_topics_use_product_name_when_given(self):
        models = FakeModels()
        [(ev, _)] = run(check_cmd(text="Hangi beden almalıyım?", productName="Erkek Tişört"), models)
        self.assertEqual(ev["data"]["topics"], ["BED"])
        run(check_cmd(), models)  # eski backend ürün adı göndermez
        run(check_cmd(productName=None), models)
        self.assertEqual(models.products, ["Erkek Tişört", None, None])

    def test_model_error_or_expired_gives_no_reply(self):
        self.assertEqual(run(check_cmd(), FakeModels(fail=True)), [])
        models = FakeModels()
        self.assertEqual(run(check_cmd(expiresAt=later(-1)), models), [])
        self.assertEqual(models.texts, [])

    def test_invalid_commands_go_to_dlq(self):
        for bad in (check_cmd(questionId=0), check_cmd(questionId="7"), check_cmd(text=""),
                    check_cmd(text="x" * 501), check_cmd(productName=5), check_cmd(productName="x" * 151),
                    {k: v for k, v in check_cmd().items() if k != "data"}):
            with self.assertRaises(m.InvalidCommand):
                run(bad, FakeModels())


if __name__ == "__main__":
    unittest.main()
