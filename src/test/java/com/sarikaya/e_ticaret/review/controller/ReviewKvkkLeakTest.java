package com.sarikaya.e_ticaret.review.controller;

import com.sarikaya.e_ticaret.IntegrationTest;
import com.sarikaya.e_ticaret.review.ReviewApiClient;
import com.sarikaya.e_ticaret.review.ReviewApiClient.Response;
import com.sarikaya.e_ticaret.review.ReviewTestData;
import com.sarikaya.e_ticaret.user.repository.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * KVKK (kriter 13, 14, 16): mağaza yanıtlarının ham JSON'unda yazarın kullanıcı adı, e-postası, telefonu,
 * kullanıcı numarası ve bunları taşıyan alan adları hiç geçmez. MASKED ve INITIALS seçiminde gerçek ad ve
 * soyad da geçmez; FULL seçiminde yalnızca "Ad Soyad" görünür. /me dışındaki tüm yorum yanıtları (hata
 * yanıtları dahil) taranır.
 */
@IntegrationTest
@AutoConfigureMockMvc
class ReviewKvkkLeakTest {
    private static final String FIRST = "Zeynep";
    private static final String LAST = "Yıldırımoğlu";
    private static final String EMAIL = "zeynep.kvkk@ornek-posta.com";
    private static final String PHONE = "05329876543";
    private static final List<String> FORBIDDEN_KEYS = List.of("\"userId\"", "\"user_id\"", "\"username\"",
            "\"email\"", "\"phone\"", "\"firstName\"", "\"lastName\"", "\"first_name\"", "\"last_name\"");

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

    @ParameterizedTest
    @ValueSource(strings = {"MASKED", "INITIALS", "FULL"})
    void storeResponsesNeverCarryAuthorIdentity(String mode) throws Exception {
        long product = data.product();
        long author = data.userWithDistinctId(FIRST, LAST);
        data.contactDetails(author, EMAIL, PHONE);
        data.deliveredOrder(author, product);
        String username = data.username(author);
        long other = data.user("Ali", "Veli");

        List<Response> responses = new ArrayList<>();
        Response created = api.post(listUrl(product), api.body(4, "Kumaşı kaliteli, beden tam oldu.", mode), author);
        assertEquals(201, created.status(), created.raw());
        long reviewId = created.body().get("id").asLong();
        responses.add(created);
        responses.add(api.put("/api/reviews/" + reviewId,
                api.body(5, "Kumaşı kaliteli, beden tam oldu. Tavsiye ederim.", mode), author));
        responses.add(api.post(listUrl(product), api.body(3, null, mode), author)); // 409
        responses.add(api.put("/api/reviews/" + reviewId, api.body(1, null, mode), other)); // 403
        responses.add(api.delete("/api/reviews/" + reviewId, other)); // 403
        for (Long viewer : new Long[]{null, other, author}) {
            responses.add(api.get(listUrl(product), viewer));
            responses.add(api.get(listUrl(product) + "?sort=helpful", viewer));
            responses.add(api.get(listUrl(product) + "/summary", viewer));
        }
        responses.add(api.get("/api/reviews/mine", author));

        String fullName = FIRST + " " + LAST;
        boolean sawFullName = false;
        for (Response response : responses) {
            String raw = response.raw();
            String lower = raw.toLowerCase(Locale.ROOT);
            assertFalse(raw.contains(String.valueOf(author)), raw);
            assertFalse(raw.contains(username), raw);
            assertFalse(lower.contains(EMAIL), raw);
            assertFalse(raw.contains("5329876543"), raw);
            for (String key : FORBIDDEN_KEYS) {
                assertFalse(raw.contains(key), key + " → " + raw);
            }
            if (mode.equals("FULL")) {
                sawFullName |= raw.contains(fullName);
                assertFalse(raw.replace(fullName, "").contains(FIRST), raw);
                assertFalse(raw.replace(fullName, "").contains(LAST), raw);
            } else {
                assertFalse(raw.contains(FIRST) || lower.contains("zeynep"), raw);
                assertFalse(raw.contains(LAST) || lower.contains("yıldırım"), raw);
            }
        }
        assertEquals(mode.equals("FULL"), sawFullName);
        // Listede yorum gerçekten var (boş yanıtla geçmesin).
        assertTrue(api.get(listUrl(product), null).raw().contains("\"id\":" + reviewId));
    }

    private static String listUrl(long productId) {
        return "/api/products/" + productId + "/reviews";
    }
}
