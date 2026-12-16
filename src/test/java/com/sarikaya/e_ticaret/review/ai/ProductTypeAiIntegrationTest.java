package com.sarikaya.e_ticaret.review.ai;

import com.sarikaya.e_ticaret.IntegrationTest;
import com.sarikaya.e_ticaret.review.ReviewTestData;
import com.sarikaya.e_ticaret.review.service.ProductTypes;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.AmqpIOException;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Ürün türü isteği ve yanıtı (adım 15, P2): istek bir kez gider, yanıt adla eşleşirse yazılır, admin ezilmez. */
@IntegrationTest
class ProductTypeAiIntegrationTest {
    @Autowired private JdbcTemplate jdbc;
    @Autowired private NamedParameterJdbcTemplate named;
    @Autowired private ProductTypeHandler handler;
    @Autowired private ProductTypes productTypes;
    private final JsonMapper json = JsonMapper.builder().build();
    private ReviewTestData data;
    private long product;

    @BeforeEach
    void setUp() {
        data = new ReviewTestData(jdbc);
        product = data.product();
    }

    @AfterEach
    void tearDown() {
        data.cleanup();
    }

    private String name(long id) {
        return jdbc.queryForObject("SELECT name FROM products WHERE id = ?", String.class, id);
    }

    private Map<String, Object> row(long id) {
        return jdbc.queryForMap("""
                SELECT product_type, product_type_source, product_type_confidence, product_type_name,
                       product_type_requested_name, product_type_requested_at FROM products WHERE id = ?""", id);
    }

    /** Test veritabanında başka ürünler de olabilir: ürün sıraya girene kadar tur atar. */
    private void requestUntilSent(ProductTypeRequester requester, long id) {
        for (int i = 0; i < 200 && row(id).get("product_type_requested_at") == null; i++) {
            requester.requestDue();
        }
        assertEquals(name(id), row(id).get("product_type_requested_name"));
    }

    private ProductTypeEvents.Classified classified(long id, String name, String type, double confidence) {
        return new ProductTypeEvents.Classified(UUID.randomUUID().toString(), id, name, type, confidence, "tur-v3");
    }

    @Test
    void requestGoesOnceAndNotWhenBrokerFails() {
        RabbitTemplate broken = mock(RabbitTemplate.class);
        when(broken.invoke(any())).thenThrow(new AmqpIOException(new IOException("broker kapalı")));
        new ProductTypeRequester(named, broken, json, Duration.ofHours(6)).requestDue();
        assertNull(row(product).get("product_type_requested_at"));

        ProductTypeRequester requester = new ProductTypeRequester(named, mock(RabbitTemplate.class), json, Duration.ofHours(6));
        requestUntilSent(requester, product);
        Object sentAt = row(product).get("product_type_requested_at");
        requester.requestDue();
        assertEquals(sentAt, row(product).get("product_type_requested_at")); // yanıt beklenirken yinelenmez

        // Yanıt geldi: aynı ad için bir daha sorulmaz. Ad değişince yeniden sorulur.
        handler.handle(classified(product, name(product), "elektronik", 0.99));
        jdbc.update("UPDATE products SET product_type_requested_at = NULL, product_type_requested_name = NULL WHERE id = ?", product);
        for (int i = 0; i < 50; i++) {
            requester.requestDue();
        }
        assertNull(row(product).get("product_type_requested_at"));
        jdbc.update("UPDATE products SET name = name || ' yeni' WHERE id = ?", product);
        requestUntilSent(requester, product);
    }

    @Test
    void confidentAnswerIsStoredAndUsedWhenCategoriesGiveNothing() {
        handler.handle(classified(product, name(product), "beyaz eşya", 0.991));
        Map<String, Object> r = row(product);
        assertEquals("beyaz esya", r.get("product_type"));
        assertEquals("AI", r.get("product_type_source"));
        ProductTypes.Resolution resolution = productTypes.resolve(product);
        assertEquals(ProductTypes.Source.AI, resolution.source());
        assertEquals(Set.of("beyaz esya"), resolution.types());
    }

    @Test
    void unsureOrUnknownLabelLeavesTypeEmptyButRemembersName() {
        handler.handle(classified(product, name(product), null, 0.6));
        Map<String, Object> r = row(product);
        assertNull(r.get("product_type"));
        assertNull(r.get("product_type_source"));
        assertEquals(name(product), r.get("product_type_name"));
        assertEquals(ProductTypes.Source.NONE, productTypes.resolve(product).source());

        handler.handle(classified(product, name(product), "uzay gemisi", 0.99));
        assertNull(row(product).get("product_type"));
    }

    @Test
    void staleNameAdminChoiceAndDeletedProductAreIgnored() {
        handler.handle(classified(product, "Eski ad", "gıda", 0.99));
        assertNull(row(product).get("product_type_name"));

        jdbc.update("UPDATE products SET product_type = 'kitap', product_type_source = 'ADMIN' WHERE id = ?", product);
        handler.handle(classified(product, name(product), "gıda", 0.99));
        assertEquals("kitap", row(product).get("product_type"));
        assertEquals("ADMIN", row(product).get("product_type_source"));

        handler.handle(classified(999_999_999L, "Yok", "gıda", 0.99)); // hata yok, DLQ yok
        assertTrue(true);
    }
}
