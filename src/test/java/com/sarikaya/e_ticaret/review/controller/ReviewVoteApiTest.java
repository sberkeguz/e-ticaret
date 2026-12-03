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
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** P7: faydalı oyu. Kişi başı bir oy; satın alma şartı yok; kendi yorumuna ve admin oy veremez. */
@IntegrationTest
@AutoConfigureMockMvc
class ReviewVoteApiTest {
    private static final String TEXT = "Kumaşı kaliteli, beden tam oldu.";

    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private UserRepository users;

    private ReviewTestData data;
    private ReviewApiClient api;
    private long product;
    private long author;
    private long review;

    @BeforeEach
    void setUp() {
        data = new ReviewTestData(jdbc);
        api = new ReviewApiClient(mvc, users);
        product = data.product();
        author = data.user("Berke", "Güz");
        review = data.review(product, author, 5, TEXT, "PUBLISHED");
    }

    @AfterEach
    void tearDown() {
        data.cleanup();
    }

    @Test
    void voteIsIdempotentAndCanBeTakenBack() throws Exception {
        long voter = data.user("Ayşe", "Kaya"); // siparişi yok: satın alma şartı aranmaz

        JsonNode first = api.expect(vote(voter), 200);
        assertEquals(Set.of("helpfulCount", "votedByMe"), fieldNames(first));
        assertEquals(1, first.get("helpfulCount").asInt());
        assertTrue(first.get("votedByMe").asBoolean());
        JsonNode again = api.expect(vote(voter), 200);
        assertEquals(1, again.get("helpfulCount").asInt());
        assertTrue(again.get("votedByMe").asBoolean());

        JsonNode item = api.expect(api.get(listUrl(), voter), 200).get("items").get(0);
        assertEquals(1, item.get("helpfulCount").asInt());
        assertTrue(item.get("votedByMe").asBoolean());

        JsonNode removed = api.expect(unvote(voter), 200);
        assertEquals(0, removed.get("helpfulCount").asInt());
        assertFalse(removed.get("votedByMe").asBoolean());
        JsonNode removedAgain = api.expect(unvote(voter), 200);
        assertEquals(0, removedAgain.get("helpfulCount").asInt());
        assertFalse(api.expect(api.get(listUrl(), voter), 200).get("items").get(0).get("votedByMe").asBoolean());
    }

    @Test
    void votesOfDifferentUsersAddUp() throws Exception {
        for (int i = 0; i < 3; i++) {
            api.expect(vote(data.user("Oy", "Veren" + i)), 200);
        }
        assertEquals(3, api.expect(api.get(listUrl(), null), 200).get("items").get(0).get("helpfulCount").asInt());
        assertEquals(3, jdbc.queryForObject("SELECT helpful_count FROM product_reviews WHERE id = ?", Integer.class, review));
    }

    @Test
    void twentyParallelVotesOfOneUserCountOnce() throws Exception {
        long voter = data.user("Ayşe", "Kaya");
        ExecutorService pool = Executors.newFixedThreadPool(20);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Response>> calls = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                calls.add(pool.submit(() -> {
                    start.await();
                    return vote(voter);
                }));
            }
            start.countDown();
            for (Future<Response> call : calls) {
                Response response = call.get(30, TimeUnit.SECONDS);
                assertEquals(200, response.status(), response.raw());
                assertEquals(1, response.body().get("helpfulCount").asInt());
            }
        } finally {
            pool.shutdownNow();
        }
        assertEquals(1, jdbc.queryForObject("SELECT helpful_count FROM product_reviews WHERE id = ?", Integer.class, review));
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM review_votes WHERE review_id = ?", Integer.class, review));
    }

    @Test
    void ownReviewAdminAndGuestCannotVote() throws Exception {
        assertForbidden(vote(author), "CANNOT_VOTE_OWN");
        assertForbidden(unvote(author), "CANNOT_VOTE_OWN");
        long admin = data.user("Ada", "Yönetici", "ADMIN");
        assertForbidden(vote(admin), "ADMIN_CANNOT_VOTE");
        assertForbidden(unvote(admin), "ADMIN_CANNOT_VOTE");
        assertEquals(403, api.put(voteUrl(review), null, null).status());
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM review_votes WHERE review_id = ?", Integer.class, review));
    }

    @Test
    void onlyPublishedReviewsOfVisibleProductsCanBeVotedOn() throws Exception {
        long voter = data.user("Ayşe", "Kaya");
        for (String status : List.of("IN_REVIEW", "REJECTED", "HIDDEN", "DELETED")) {
            long other = data.review(data.product(), data.user("X", "Y"), 3, TEXT, status);
            assertNotFound(api.put(voteUrl(other), null, voter));
            assertNotFound(api.delete(voteUrl(other), voter));
        }
        long inactive = data.product(false, false);
        assertNotFound(api.put(voteUrl(data.review(inactive, data.user("X", "Y"), 3, TEXT, "PUBLISHED")), null, voter));
        long testProduct = data.product(true, true);
        assertNotFound(api.put(voteUrl(data.review(testProduct, data.user("X", "Y"), 3, TEXT, "PUBLISHED")), null, voter));
        assertNotFound(api.put(voteUrl(Long.MAX_VALUE), null, voter));
        assertEquals(400, api.put("/api/reviews/abc/vote", null, voter).status());
    }

    @Test
    void hiddenReviewKeepsItsVotesAndGetsThemBackOnRestore() throws Exception {
        api.expect(vote(data.user("Ayşe", "Kaya")), 200);
        long voter = data.user("Ali", "Veli");
        api.expect(vote(voter), 200);
        jdbc.update("UPDATE product_reviews SET status = 'HIDDEN' WHERE id = ?", review);

        assertEquals(0, api.expect(api.get(listUrl(), null), 200).get("items").size());
        assertNotFound(api.put(voteUrl(review), null, data.user("Can", "Demir")));
        assertNotFound(unvote(voter));

        jdbc.update("UPDATE product_reviews SET status = 'PUBLISHED' WHERE id = ?", review);
        JsonNode item = api.expect(api.get(listUrl(), voter), 200).get("items").get(0);
        assertEquals(2, item.get("helpfulCount").asInt());
        assertTrue(item.get("votedByMe").asBoolean());
    }

    @Test
    void votesAreRateLimitedPerUser() throws Exception {
        long voter = data.user("Ayşe", "Kaya");
        for (int i = 0; i < 30; i++) {
            api.expect(i % 2 == 0 ? vote(voter) : unvote(voter), 200);
        }
        Response limited = vote(voter);
        assertEquals(429, limited.status(), limited.raw());
        assertEquals("RATE_LIMITED", limited.code());
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM review_votes WHERE review_id = ?", Integer.class, review));
    }

    private Response vote(long userId) throws Exception {
        return api.put(voteUrl(review), null, userId);
    }

    private Response unvote(long userId) throws Exception {
        return api.delete(voteUrl(review), userId);
    }

    private static void assertForbidden(Response response, String code) {
        assertEquals(403, response.status(), response.raw());
        assertEquals(code, response.code());
        assertFalse(response.body().get("message").asString().isBlank());
    }

    private static void assertNotFound(Response response) {
        assertEquals(404, response.status(), response.raw());
        assertFalse(response.code().isBlank());
    }

    private static Set<String> fieldNames(JsonNode node) {
        Set<String> names = new HashSet<>();
        node.propertyNames().forEach(names::add);
        return names;
    }

    private String listUrl() {
        return "/api/products/" + product + "/reviews";
    }

    private static String voteUrl(long reviewId) {
        return "/api/reviews/" + reviewId + "/vote";
    }
}
