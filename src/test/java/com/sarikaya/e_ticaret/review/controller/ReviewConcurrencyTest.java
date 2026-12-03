package com.sarikaya.e_ticaret.review.controller;

import com.sarikaya.e_ticaret.IntegrationTest;
import com.sarikaya.e_ticaret.review.ReviewApiClient;
import com.sarikaya.e_ticaret.review.ReviewApiClient.Response;
import com.sarikaya.e_ticaret.review.ReviewTestData;
import com.sarikaya.e_ticaret.user.repository.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** P5: aynı kullanıcı aynı ürüne aynı anda iki yorum gönderirse tek satır oluşur, diğeri 409 alır. */
@IntegrationTest
@AutoConfigureMockMvc
class ReviewConcurrencyTest {
    private static final int ROUNDS = 5;

    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private UserRepository users;

    private ReviewTestData data;
    private ReviewApiClient api;

    @BeforeEach
    void setUp() {
        data = new ReviewTestData(jdbc);
        api = new ReviewApiClient(mvc, users);
    }

    @AfterEach
    void tearDown() {
        data.cleanup();
    }

    @Test
    void twoParallelPostsCreateOneReviewAndOneConflict() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < ROUNDS; round++) {
                long product = data.product();
                long buyer = data.user("Berke", "Güz");
                data.deliveredOrder(buyer, product);
                CountDownLatch start = new CountDownLatch(1);
                List<Future<Response>> calls = new ArrayList<>();
                for (int i = 0; i < 2; i++) {
                    String body = api.body(1 + i, "Aynı anda gönderilen değerlendirme " + i, "MASKED");
                    calls.add(pool.submit(() -> {
                        start.await();
                        return api.post("/api/products/" + product + "/reviews", body, buyer);
                    }));
                }
                start.countDown();
                List<Integer> statuses = new ArrayList<>();
                for (Future<Response> call : calls) {
                    Response response = call.get(30, TimeUnit.SECONDS);
                    statuses.add(response.status());
                    if (response.status() == 409) {
                        assertEquals("REVIEW_ALREADY_EXISTS", response.code());
                    }
                }
                statuses.sort(null);
                assertEquals(List.of(201, 409), statuses, "tur " + round);
                assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM product_reviews WHERE product_id = ?",
                        Integer.class, product));
                assertEquals(1, jdbc.queryForObject(
                        "SELECT rating_count FROM product_review_stats WHERE product_id = ?", Integer.class, product));
            }
        } finally {
            pool.shutdownNow();
        }
    }
}
