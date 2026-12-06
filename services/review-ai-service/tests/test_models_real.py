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

    def test_three_stars_skip_sentiment(self):
        o = self.m.analyze(3, "Fena değil")
        self.assertIsNone(o["sentimentPositive"])
