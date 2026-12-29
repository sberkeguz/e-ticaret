"""Gerçek modellerle kısa kontrol. Model klasörü yoksa atlanır: REVIEW_AI_TEST_MODELS=<klasör> python -m unittest"""
import os
import unittest

MODELS = os.environ.get("REVIEW_AI_TEST_MODELS")


@unittest.skipUnless(MODELS, "REVIEW_AI_TEST_MODELS verilmedi (gerçek model gerekir)")
class RealModelTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        from app.analyze import Models
        cls.m = Models(MODELS)

    def test_mixed_review_is_not_queued(self):
        # Sahip örneği: karışık yorum 4 yıldızda çelişki sayılmamalı (duygu v1 bunu kuyruğa atıyordu).
        for rating, text in ((4, "Telefon güzel ama kamerası kötü"),
                             (5, "Kumaşı çok güzel, sadece biraz dar geldi"),
                             (4, "Lezzeti iyi ama paketi biraz ezik geldi")):
            with self.subTest(text=text):
                o = self.m.analyze(rating, text)
                self.assertFalse(o["sentimentMismatch"])
                self.assertFalse(o["modelMismatch"])

    def test_clear_contradictions_are_queued(self):
        for rating, text in ((5, "Berbat, iki günde bozuldu, sakın almayın"),
                             (1, "Harika ürün, çok memnunum, herkese tavsiye ederim")):
            with self.subTest(rating=rating):
                o = self.m.analyze(rating, text)
                self.assertTrue(o["sentimentMismatch"] or o["modelMismatch"])

    def test_consistent_reviews_are_not_queued(self):
        for rating, text in ((5, "Mükemmel"), (1, "Berbat ürün"), (3, "Fena değil")):
            with self.subTest(rating=rating):
                o = self.m.analyze(rating, text)
                self.assertFalse(o["sentimentMismatch"] or o["modelMismatch"])

    def test_offensive_reviews_are_flagged(self):
        # Kelime listesinin kaçırdığı türler: bağlamla hakaret, gizlenmiş yazım, tehdit, argo. Cümleler eğitim
        # şablonlarında yok (Müdür 2026-12-08: ezber değil genelleme ölçülsün).
        for text in ("Bu kargocuyu işe alanın aklına şaşayım, mal herif kutuyu ezmiş.",
                     "S.i.k.t.i.r olun gidin paramı iade edin",
                     "Bir daha geç getirirsen o kuryenin bacaklarını kırarım",
                     "Hıyar ağası gibi davranan satıcı, kaba saba adam"):
            with self.subTest(text=text):
                self.assertTrue(self.m.analyze(1, text)["offensive"])

    def test_harsh_or_double_meaning_reviews_are_not_flagged(self):
        for text in ("Kutunun içinden çıkan malzemeler eksiksizdi, montaj kolay.",
                     "Salatalık ve hıyar turşusu için ideal kavanoz.",
                     "Kargo resmen felaketti, kutu yamulmuş ama ürün sağlam.",
                     "Fiyatı çok yüksek, rezalet bir zam yapmışlar."):
            with self.subTest(text=text):
                self.assertFalse(self.m.analyze(2, text)["offensive"])

    def test_topics_with_and_without_product_name(self):
        # Konu modeli v8: (ürün adı, metin) çifti; ürün adı yoksa da çalışır. Yorum ve soru aynı yolu kullanır.
        for product, text, code in (("Erkek Basic Pamuklu Tişört", "Kalıbı dar, bir beden büyük alın", "BED"),
                                    (None, "Kargo çok hızlı geldi, paketleme özenliydi", "KRG"),
                                    ("Samsung Galaxy A55 Akıllı Telefon", "Bataryası kaç saat dayanıyor?", "PIL")):
            with self.subTest(text=text):
                self.assertIn(code, self.m.topics(text, product))
                self.assertEqual(self.m.analyze(5, text, product)["topics"], self.m.topics(text, product))

    def test_question_offensive_score_matches_analysis(self):
        # Ürün sorusu yolu (yalnız küfür modeli) yorum analizindeki puanla aynı sonucu verir.
        for text, bad in (("Bu ürün kaç gramdır, kutusunda ne var?", False),
                          ("Mal herif satıcı, sorularıma neden cevap vermiyorsun?", True)):
            with self.subTest(text=text):
                score, offensive = self.m.offensive_score(text)
                self.assertEqual(offensive, bad)
                self.assertAlmostEqual(score, self.m.analyze(3, text)["offensiveScore"], places=5)

    def test_three_stars_plain_text_not_flagged(self):
        for text in ("Fena değil, fiyatına göre idare eder.", "Ortalama bir ürün, ne iyi ne kötü."):
            with self.subTest(text=text):
                o = self.m.analyze(3, text)
                self.assertIsNotNone(o["sentimentPositive"])
                self.assertFalse(o["sentimentMismatch"])

    def test_three_stars_extreme_text_flagged(self):
        # Sahip kararı 2026-12-09: 3 yıldızda çok olumsuz ya da çok olumlu metin kuyruğa düşer.
        for text in ("Rezalet bir alışveriş, kutudan kırık çıktı, paramı çöpe attım.",
                     "Mükemmel, bayıldım, hayatımda aldığım en güzel ürün, herkese tavsiye ederim."):
            with self.subTest(text=text):
                self.assertTrue(self.m.analyze(3, text)["sentimentMismatch"])

    def test_embed_keeps_input_order(self):
        # embed metinleri uzunluğa göre sıralayıp işler; sonuç yine girdi sırasında olmalı ve tek tek
        # hesaplanan vektörlerle aynı çıkmalı (doldurma maskeyle dışarıda kalır).
        texts = ["Kargo çok hızlı geldi, paketleme de özenliydi, satıcıya teşekkürler",
                 "Güzel", "Kumaşı ince ama fiyatına göre idare eder", "Bozuk geldi"]
        together = self.m.embed(texts, batch=3)
        self.assertEqual(together.shape[0], len(texts))
        for i, t in enumerate(texts):
            with self.subTest(text=t):
                alone = self.m.embed([t])[0]
                self.assertGreater(float((together[i] * alone).sum()), 0.999)

    def test_embed_empty_is_none(self):
        self.assertIsNone(self.m.embed([]))
