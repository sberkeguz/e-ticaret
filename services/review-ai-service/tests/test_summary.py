"""Özet sözleşmesi testleri: RabbitMQ ve gerçek Claude yok (sahte istemci). Çalıştırma: python -m unittest"""
import json
import re
import sys
import types
import unittest
import uuid
from datetime import datetime, timedelta, timezone
from pathlib import Path

sys.modules.setdefault("pika", types.SimpleNamespace(exceptions=types.SimpleNamespace(AMQPError=Exception)))

from app import messages as m  # noqa: E402
from app import summarize as s  # noqa: E402
from app.rabbit import SummaryConsumer  # noqa: E402

MID = "6f1c2a9e-3b7d-4c1e-9a55-0d2f7b8e4c10"
CONTRACT = Path(__file__).resolve().parent.parent / "contract"


def later(h=1):
    return (datetime.now(timezone.utc) + timedelta(hours=h)).strftime("%Y-%m-%dT%H:%M:%S.000Z")


def cmd(**over):
    body = json.loads((CONTRACT / "examples" / "review-summary-requested.v1.json").read_text(encoding="utf-8"))
    body["data"]["expiresAt"] = later()
    body["data"].update(over)
    return body


class FakeWriter:
    version = "claude:test-model"

    def __init__(self, text="Müşteriler ürünün taze geldiğini söylüyor. Fiyatı bazılarına yüksek geliyor.",
                 used=(9001, 9002), error=None, model_version="claude:test-model"):
        self.text, self.used, self.error, self.model_version = text, list(used), error, model_version
        self.calls = []

    def write(self, d):
        self.calls.append(d)
        if self.error:
            raise self.error
        return self.text, self.used, self.model_version


def run(body, writer=None):
    return SummaryConsumer("amqp://x", writer or FakeWriter()).handle(json.dumps(body).encode("utf-8"))


def schema_props(name):
    return json.loads((CONTRACT / name).read_text(encoding="utf-8"))["properties"]["data"]["properties"]


class ContractTest(unittest.TestCase):
    def test_example_command_produces_valid_generated_event(self):
        [(ev, key)] = run(cmd())
        self.assertEqual(key, "review.summary.generated")
        self.assertEqual(ev["type"], "ReviewSummaryGenerated")
        self.assertEqual(ev["messageId"], "70cf1662-0ea4-53af-be8d-382a7662889d")  # README deneme değeri
        d = ev["data"]
        props = schema_props("review-summary-generated.v1.schema.json")
        self.assertEqual(set(d), set(props))
        self.assertEqual((d["requestId"], d["productId"], d["sourceContentVersion"]), (MID, 42, 17))
        self.assertRegex(d["summary"], props["summary"]["pattern"].replace("\\u", "\\u"))
        self.assertTrue(re.fullmatch(props["generatedAt"]["pattern"], d["generatedAt"]))
        self.assertEqual(d["basedOnReviewCount"], 2)
        self.assertEqual(d["modelVersion"], "claude:test-model")

    def test_failed_event_matches_schema_and_has_no_free_text(self):
        [(ev, key)] = run(cmd(), FakeWriter(error=s.SummaryError("MODEL_UNAVAILABLE", True)))
        self.assertEqual(key, "review.summary.failed")
        self.assertEqual(ev["messageId"], "56fedcf6-8152-52e0-93bb-a20da2c55827")
        self.assertEqual(set(ev["data"]), set(schema_props("review-summary-failed.v1.schema.json")))
        self.assertEqual((ev["data"]["errorCode"], ev["data"]["retryable"]), ("MODEL_UNAVAILABLE", True))

    def test_unexpected_error_is_internal_and_retryable(self):
        [(ev, _)] = run(cmd(), FakeWriter(error=RuntimeError("yorum metni burada olabilir")))
        self.assertEqual((ev["data"]["errorCode"], ev["data"]["retryable"]), ("INTERNAL", True))
        self.assertNotIn("yorum metni", json.dumps(ev, ensure_ascii=False))

    def test_expired_command_gets_no_reply_and_no_model_call(self):
        w = FakeWriter()
        self.assertEqual(run(cmd(expiresAt="2020-01-01T00:00:00Z"), w), [])
        self.assertEqual(w.calls, [])

    def test_invalid_commands_go_to_dlq(self):
        bad = [cmd(reviews=cmd()["data"]["reviews"][:4]), cmd(maxSummaryChars=4001), cmd(productId=0),
               cmd(expiresAt="yarın"), {**cmd(), "type": "X"}, {**cmd(), "messageId": "x"}]
        for body in bad:
            with self.assertRaises(m.InvalidCommand):
                run(body)
        with self.assertRaises(m.InvalidCommand):
            SummaryConsumer("amqp://x", FakeWriter()).handle(b"\xff{")

    def test_other_language_fails_without_model_call(self):
        w = FakeWriter()
        [(ev, _)] = run(cmd(language="en"), w)
        self.assertEqual((ev["data"]["errorCode"], ev["data"]["retryable"]), ("UNSUPPORTED_LANGUAGE", False))
        self.assertEqual(w.calls, [])

    def test_unknown_or_missing_used_ids_fall_back_to_all_reviews(self):
        n = len(cmd()["data"]["reviews"])
        for used in ([], [123456], ["x"]):
            [(ev, _)] = run(cmd(), FakeWriter(used=used))
            self.assertEqual(ev["data"]["basedOnReviewCount"], n)

    def test_bad_model_version_replaced(self):
        [(ev, _)] = run(cmd(), FakeWriter(model_version="claude:bad version!"))
        self.assertEqual(ev["data"]["modelVersion"], "claude:test-model")


class CleanTest(unittest.TestCase):
    def test_strips_markdown_newlines_and_forbidden_chars(self):
        out = s.clean_summary("**Güzel** ürün.\nTaze​ geldi.\t# Paket iyi.", 4000)
        self.assertEqual(out, "Güzel ürün. Taze geldi. Paket iyi.")

    def test_links_contacts_html_rejected(self):
        for t in ("Bakın www.ornek.com", "Yaz: a@b.com", "Ara 0532 123 45 67", "İyi <b>ürün</b>",
                  "https://x.y güzel", "ornek.com.tr sitesinden"):
            with self.assertRaises(s.SummaryError):
                s.clean_summary(t, 4000)

    def test_long_text_cut_at_sentence_end(self):
        self.assertEqual(s.clean_summary("Bir iki üç. Dört beş altı yedi.", 20), "Bir iki üç.")
        self.assertEqual(len(s.clean_summary("a" * 50, 10)), 10)

    def test_surrogates_and_noncharacters_removed(self):
        out = s.clean_summary("Taze\ud800 geldi\ufffd.\uffff Güzel\ufffe.", 4000)
        self.assertEqual(out, "Taze geldi . Güzel .")
        out.encode("utf-8")  # yayında encode hatası olmamalı

    def test_empty_rejected(self):
        for t in ("", "  \n ", "***", None):
            with self.assertRaises(s.SummaryError):
                s.clean_summary(t, 100)

    def test_normal_turkish_numbers_kept(self):
        t = "1 kg paket 2 günde geldi. 5 yıldız verenler çoğunlukta."
        self.assertEqual(s.clean_summary(t, 4000), t)


class PromptTest(unittest.TestCase):
    def test_user_message_carries_only_needed_fields(self):
        d = cmd()["data"]
        msg = json.loads(s.user_message(d))
        self.assertNotIn("createdAt", json.dumps(msg))
        self.assertEqual(len(msg["reviews"]), len(d["reviews"]))
        self.assertEqual(msg["reviews"][0]["text"], d["reviews"][0]["text"])


@unittest.skipUnless(__import__("importlib").util.find_spec("anthropic"), "anthropic yok")
class ClaudeWriterTest(unittest.TestCase):
    def _writer(self, resp=None, error=None):
        sent = {}

        def create(**kw):
            sent.update(kw)
            if error:
                raise error
            return resp

        client = types.SimpleNamespace(beta=types.SimpleNamespace(messages=types.SimpleNamespace(create=create)))
        return s.ClaudeWriter("claude-sonnet-5-5", "low", client=client), sent

    @staticmethod
    def _resp(stop="end_turn", text='{"summary": "Taze geldi.", "usedReviewIds": [9001]}'):
        return types.SimpleNamespace(stop_reason=stop, model="claude-sonnet-5-5",
                                     content=[types.SimpleNamespace(type="thinking"),
                                              types.SimpleNamespace(type="text", text=text)])

    def test_request_shape_and_result(self):
        w, sent = self._writer(self._resp())
        d = cmd()["data"]
        self.assertEqual(w.write(d), ("Taze geldi.", [9001], "claude:claude-sonnet-5-5"))
        self.assertEqual(sent["model"], "claude-sonnet-5-5")
        self.assertEqual(sent["output_config"]["effort"], "low")
        self.assertEqual(sent["output_config"]["format"]["type"], "json_schema")
        self.assertEqual(sent["fallbacks"], "default")
        self.assertNotIn("thinking", sent)
        self.assertNotIn(d["reviews"][0]["text"], sent["system"])  # yorumlar talimat değil, veri tarafında

    def test_refusal_and_cut_output(self):
        w, _ = self._writer(self._resp(stop="refusal"))
        with self.assertRaises(s.SummaryError) as e:
            w.write(cmd()["data"])
        self.assertEqual((e.exception.code, e.exception.retryable), ("INTERNAL", False))
        w, _ = self._writer(self._resp(stop="max_tokens"))
        with self.assertRaises(s.SummaryError):
            w.write(cmd()["data"])
        w, _ = self._writer(self._resp(text="düz metin"))
        with self.assertRaises(s.SummaryError):
            w.write(cmd()["data"])

    def test_connection_error_is_retryable_unavailable(self):
        import anthropic
        import httpx2 as httpx
        err = anthropic.APIConnectionError(request=httpx.Request("POST", "https://api.anthropic.com/v1/messages"))
        w, _ = self._writer(error=err)
        with self.assertRaises(s.SummaryError) as e:
            w.write(cmd()["data"])
        self.assertEqual((e.exception.code, e.exception.retryable), ("MODEL_UNAVAILABLE", True))


class FakeHTTP:
    def __init__(self, payload=None, error=None):
        self.payload, self.error, self.req = payload, error, None

    def __call__(self, req, timeout=None):
        self.req = req
        if self.error:
            raise self.error
        data = json.dumps(self.payload).encode("utf-8")
        return _Resp(data)


class _Resp:
    def __init__(self, data):
        self.data = data

    def read(self):
        return self.data

    def __enter__(self):
        return self

    def __exit__(self, *a):
        return False


def or_payload(content='{"summary": "Taze geldi.", "usedReviewIds": [9001]}', finish="stop"):
    return {"model": "google/gemma-4-31b-it:free",
            "choices": [{"finish_reason": finish, "message": {"role": "assistant", "content": content}}]}


class OpenRouterWriterTest(unittest.TestCase):
    def test_request_and_result(self):
        http = FakeHTTP(or_payload())
        w = s.OpenRouterWriter("anahtar", "google/gemma-4-31b-it:free", opener=http)
        d = cmd()["data"]
        self.assertEqual(w.write(d), ("Taze geldi.", [9001], "openrouter:google-gemma-4-31b-it:free"))
        self.assertEqual(http.req.full_url, "https://openrouter.ai/api/v1/chat/completions")
        self.assertEqual(http.req.get_header("Authorization"), "Bearer anahtar")
        body = json.loads(http.req.data.decode("utf-8"))
        self.assertEqual(body["model"], "google/gemma-4-31b-it:free")
        self.assertEqual(body["response_format"]["type"], "json_schema")
        self.assertNotIn(d["reviews"][0]["text"], body["messages"][0]["content"])  # yorumlar sistem mesajında değil
        self.assertTrue(re.fullmatch(r"[A-Za-z0-9._:+-]{1,100}", w.version))

    def test_fenced_json_accepted(self):
        w = s.OpenRouterWriter("k", "m", opener=FakeHTTP(or_payload('```json\n{"summary": "İyi.", "usedReviewIds": []}\n```')))
        self.assertEqual(w.write(cmd()["data"])[0], "İyi.")

    def test_errors_mapped(self):
        import io
        import urllib.error

        def http_err(code):
            return urllib.error.HTTPError("u", code, "x", {}, io.BytesIO(b"{}"))
        cases = [(http_err(429), ("MODEL_UNAVAILABLE", True)), (http_err(401), ("MODEL_UNAVAILABLE", True)),
                 (http_err(400), ("INVALID_REQUEST", True)), (urllib.error.URLError("x"), ("MODEL_UNAVAILABLE", True))]
        for err, want in cases:
            with self.assertRaises(s.SummaryError) as e:
                s.OpenRouterWriter("k", "m", opener=FakeHTTP(error=err)).write(cmd()["data"])
            self.assertEqual((e.exception.code, e.exception.retryable), want)
        for payload in ({"error": {"code": 429}}, or_payload(finish="length"), or_payload(content="düz metin"),
                        {"choices": []}):
            with self.assertRaises(s.SummaryError):
                s.OpenRouterWriter("k", "m", opener=FakeHTTP(payload)).write(cmd()["data"])

    def test_end_to_end_through_consumer(self):
        w = s.OpenRouterWriter("k", "google/gemma-4-31b-it:free", opener=FakeHTTP(or_payload()))
        [(ev, key)] = run(cmd(), w)
        self.assertEqual(key, "review.summary.generated")
        self.assertEqual(ev["data"]["summary"], "Taze geldi.")
        self.assertEqual(ev["data"]["basedOnReviewCount"], 1)


if __name__ == "__main__":
    unittest.main()
