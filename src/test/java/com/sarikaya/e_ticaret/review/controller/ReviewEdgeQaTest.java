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

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** QA: yorum API'lerinin kenar durumları (imleç, admin süzgeci, görünen isim, sayfalama). */
@IntegrationTest
@AutoConfigureMockMvc
class ReviewEdgeQaTest {
    private static final String TEXT = "Ürün gayet güzel, tavsiye ederim.";

    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private UserRepository users;

    private ReviewTestData data;
    private ReviewApiClient api;
    private long product;

    @BeforeEach
    void setUp() {
        data = new ReviewTestData(jdbc);
        api = new ReviewApiClient(mvc, users);
        product = data.product();
    }

    @AfterEach
    void tearDown() {
        data.cleanup();
    }

    /**
     * QA-HATA: Misafirin uydurduğu, zaman damgası PostgreSQL aralığının dışında kalan imleç 400 INVALID_CURSOR
     * yerine 500 INTERNAL_ERROR döndürüyor (ve sunucu loguna yığın izi yazılıyor).
     */
    @Test
    void cursorWithTimestampOutsideDatabaseRangeIsRejectedAs400() throws Exception {
        for (String raw : List.of("v1|NEWEST|0|-9223372036854775808|1", "v1|HIGHEST|5|-9223372036854775808|1")) {
            String sort = raw.split("\\|")[1].toLowerCase();
            Response response = api.get("/api/products/" + product + "/reviews?sort=" + sort + "&cursor=" + cursor(raw), null);
            assertEquals(400, response.status(), raw + " → " + response.raw());
            assertEquals("INVALID_CURSOR", response.code());
        }
    }

    /**
     * QA-HATA (düşük, yalnızca admin): Geçerli biçimde ama aşırı tarih içeren süzgeç 400 INVALID_PARAMETER yerine
     * 500 döndürüyor ("to" günü + 1 taşıyor; "from" veritabanı aralığının dışında).
     */
    @Test
    void adminDateFilterAtTheEdgesIsRejectedAs400() throws Exception {
        long admin = data.user("Ada", "Yönetici", "ADMIN");
        for (String query : List.of("to=+999999999-12-31", "from=+300000-01-01")) {
            Response response = api.get("/api/admin/reviews?" + query, admin);
            assertEquals(400, response.status(), query + " → " + response.raw());
            assertEquals("INVALID_PARAMETER", response.code());
        }
    }

    /**
     * QA-HATA: Görünen isim içerik filtresinden geçmiyor. Profilde soyadını bir bağlantı yapan kullanıcı "tam isim"
     * seçerek bağlantıyı mağazaya (misafir listesine) filtresiz yayımlatabiliyor. Metin temiz olduğu için yorum
     * doğrudan PUBLISHED oluyor.
     */
    @Test
    void fullDisplayNameCannotSmuggleALinkPastTheFilter() throws Exception {
        long buyer = data.user("Ucuzu", "www.rakip-dukkan.com");
        data.deliveredOrder(buyer, product);

        Response created = api.post("/api/products/" + product + "/reviews", api.body(5, TEXT, "FULL"), buyer);
        assertEquals(201, created.status(), created.raw());

        Response list = api.get("/api/products/" + product + "/reviews", null);
        assertEquals(200, list.status());
        assertFalse(list.raw().contains("rakip-dukkan"), "filtrelenmemiş bağlantı mağazada: " + list.raw());
    }

    /**
     * Bilinen sınır (Direktör kararı, kabul edildi): "En yüksek" sıralamasında sayfalar arasında puanı yükseltilen
     * yorum, okunmuş sayfaların bölgesine taşındığı için o gezintide görünmez. Seyrek bir durumdur; liste
     * yenilenince yorum görünür. Bu test davranışı belgeler (bkz. ReviewSort); değişirse bilinçli olarak
     * güncellenmelidir.
     */
    @Test
    void highestSortSkipsAReviewWhoseRatingIsRaisedBetweenPagesKnownLimitation() throws Exception {
        long first = buyer("Ali", "Bir");
        long second = buyer("Ayşe", "İki");
        api.expect(api.post(listUrl(), api.body(5, TEXT, "MASKED"), first), 201);
        long edited = api.expect(api.post(listUrl(), api.body(4, TEXT + " İkinci.", "MASKED"), second), 201)
                .get("id").asLong();

        JsonNode page1 = api.expect(api.get(listUrl() + "?sort=highest&size=1", null), 200);
        Set<Long> seen = new HashSet<>(ids(page1));
        api.expect(api.put("/api/reviews/" + edited, api.body(5, TEXT + " İkinci.", "MASKED"), second), 200);

        String next = page1.get("nextCursor").asString();
        while (next != null && !next.isEmpty()) {
            JsonNode page = api.expect(api.get(listUrl() + "?sort=highest&size=1&cursor=" + next, null), 200);
            seen.addAll(ids(page));
            next = page.get("nextCursor").isNull() ? null : page.get("nextCursor").asString();
        }
        assertEquals(Set.of(ids(page1).getFirst()), seen, "bilinen sınır: puanı yükseltilen yorum bu gezintide atlanır");
        assertFalse(seen.contains(edited));
        // Liste yeniden açılınca iki yorum da görünür.
        assertEquals(2, ids(api.expect(api.get(listUrl() + "?sort=highest&size=10", null), 200)).size());
    }

    /**
     * QA-HATA (düşük, genel işleyiciden): JSON olmayan Content-Type ile yorum gönderimi 415 yerine
     * 500 INTERNAL_ERROR alıyor.
     */
    @Test
    void wrongContentTypeIsAClientErrorNotAServerError() throws Exception {
        long buyer = buyer("Berke", "Güz");
        Response response = api.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .post(listUrl()).contentType("text/plain").content(api.body(5, TEXT, "MASKED")), buyer);
        assertEquals(415, response.status(), response.raw());
        assertFalse(response.code().isBlank());
    }

    private long buyer(String first, String last) {
        long id = data.user(first, last);
        data.deliveredOrder(id, product);
        return id;
    }

    private String listUrl() {
        return "/api/products/" + product + "/reviews";
    }

    private static List<Long> ids(JsonNode page) {
        List<Long> ids = new ArrayList<>();
        page.get("items").forEach(item -> ids.add(item.get("id").asLong()));
        return ids;
    }

    private static String cursor(String raw) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.US_ASCII));
    }
}
