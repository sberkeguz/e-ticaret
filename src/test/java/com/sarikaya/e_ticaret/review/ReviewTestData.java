package com.sarikaya.e_ticaret.review;

import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Yorum testleri için kullanıcı, ürün, sipariş ve ödeme satırları. Oluşturulan her şey kayda alınır ve
 * {@link #cleanup()} hepsini (yorumlarla birlikte) siler; testler yalnızca geçici Testcontainers
 * veritabanında çalışır.
 */
public class ReviewTestData {
    private final JdbcTemplate jdbc;
    private final List<Long> users = new ArrayList<>();
    private final List<Long> products = new ArrayList<>();
    private final List<Long> orders = new ArrayList<>();

    public ReviewTestData(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public long user(String firstName, String lastName) {
        return user(firstName, lastName, "USER");
    }

    public long user(String firstName, String lastName, String role) {
        Long id = jdbc.queryForObject("""
                INSERT INTO users (username, password, role, is_active, first_name, last_name)
                VALUES (?, 'test', ?, true, ?, ?) RETURNING id""", Long.class,
                "review-" + UUID.randomUUID(), role, firstName, lastName);
        users.add(id);
        return id;
    }

    /**
     * Kendine özgü, uzun sayısal id'li kullanıcı (ör. 987654321234). Ham JSON'da kullanıcı numarası aranırken
     * tarih ya da başka sayılarla yanlışlıkla eşleşmesin diye.
     */
    public long userWithDistinctId(String firstName, String lastName) {
        long id = 987_654_000_000L + java.util.concurrent.ThreadLocalRandom.current().nextLong(1_000_000L);
        jdbc.update("""
                INSERT INTO users (id, username, password, role, is_active, first_name, last_name)
                VALUES (?, ?, 'test', 'USER', true, ?, ?)""", id, "review-" + UUID.randomUUID(), firstName, lastName);
        users.add(id);
        return id;
    }

    public long product() {
        return product(true, false);
    }

    public long product(boolean active, boolean testProduct) {
        Long id = jdbc.queryForObject("""
                INSERT INTO products (name, price, stock, active, test_product)
                VALUES (?, 10.00, 5, ?, ?) RETURNING id""", Long.class, "Yorum ürünü " + UUID.randomUUID(),
                active, testProduct);
        products.add(id);
        return id;
    }

    /** Kullanıcı satırını ayrıca (ör. e-posta, telefon) doldurur; KVKK sızıntı testleri için. */
    public void contactDetails(long userId, String email, String phone) {
        jdbc.update("UPDATE users SET email = ?, phone = ? WHERE id = ?", email, phone, userId);
    }

    public String username(long userId) {
        return jdbc.queryForObject("SELECT username FROM users WHERE id = ?", String.class, userId);
    }

    /** Teslim edilmiş ve ödemesi alınmış sipariş: kullanıcı bu ürüne yorum yazabilir. */
    public long deliveredOrder(long userId, long productId) {
        return order(userId, productId, "DELIVERED", "PAID");
    }

    /** Kullanıcının bu ürünü içeren siparişi; paymentStatus null ise ödeme satırı açılmaz. */
    public long order(long userId, long productId, String orderStatus, String paymentStatus) {
        Long orderId = jdbc.queryForObject("""
                INSERT INTO orders (user_id, first_name, last_name, phone, city, district, neighborhood, address,
                                    total, status, created_at)
                VALUES (?, 'Test', 'Alıcı', '05550000000', 'İstanbul', 'Kadıköy', 'Moda', 'Test adres',
                        10.00, ?, now()) RETURNING id""", Long.class, userId, orderStatus);
        orders.add(orderId);
        jdbc.update("""
                INSERT INTO order_items (order_id, product_id, product_name, price, quantity)
                VALUES (?, ?, 'Yorum ürünü', 10.00, 1)""", orderId, productId);
        if (paymentStatus != null) {
            jdbc.update("""
                    INSERT INTO payments (order_id, token, attempt_id, status, created_at, reservation_started_at)
                    VALUES (?, ?, ?, ?, now(), now())""",
                    orderId, "iyz-" + UUID.randomUUID(), UUID.randomUUID(), paymentStatus);
        }
        return orderId;
    }

    /** Doğrudan SQL ile yorum (şema ve sayı testleri için). */
    public long review(long productId, long userId, int rating, String body, String status) {
        return jdbc.queryForObject("""
                INSERT INTO product_reviews (product_id, user_id, rating, body, display_name, display_name_mode, status)
                VALUES (?, ?, ?, ?, 'B**** G**', 'MASKED', ?) RETURNING id""", Long.class,
                productId, userId, rating, body, status);
    }

    /** Yorumun şu anki sürümü (admin listesindeki updatedAt); yorum yoksa rastgele bir an. */
    public java.time.Instant seen(long reviewId) {
        return jdbc.query("SELECT updated_at FROM product_reviews WHERE id = ?",
                (rs, i) -> rs.getTimestamp(1).toInstant(), reviewId).stream().findFirst().orElse(java.time.Instant.EPOCH);
    }

    public String publishBody(long reviewId) {
        return "{\"expectedUpdatedAt\":\"" + seen(reviewId) + "\"}";
    }

    public String rejectBody(long reviewId, String reason) {
        return "{\"reason\":\"" + reason + "\",\"expectedUpdatedAt\":\"" + seen(reviewId) + "\"}";
    }

    /** Gerçekten gönderilmiş bir özet isteği kaydı (ürünün sayı satırı bulunmalı); isteğin kimliği. */
    public UUID sentRequest(long productId, long contentVersion) {
        UUID id = UUID.randomUUID();
        sentRequest(id, productId, contentVersion);
        return id;
    }

    public void sentRequest(UUID requestId, long productId, long contentVersion) {
        jdbc.update("INSERT INTO review_summary_requests (request_id, product_id, content_version) VALUES (?, ?, ?)",
                requestId, productId, contentVersion);
    }

    public void cleanup() {
        for (Long productId : products) {
            jdbc.update("DELETE FROM review_votes WHERE review_id IN (SELECT id FROM product_reviews WHERE product_id = ?)", productId);
            jdbc.update("DELETE FROM product_review_revisions WHERE review_id IN (SELECT id FROM product_reviews WHERE product_id = ?)", productId);
            jdbc.update("DELETE FROM product_reviews WHERE product_id = ?", productId);
            jdbc.update("DELETE FROM product_review_summaries WHERE product_id = ?", productId);
            jdbc.update("DELETE FROM product_review_stats WHERE product_id = ?", productId);
            jdbc.update("DELETE FROM product_questions WHERE product_id = ?", productId);
        }
        for (Long userId : users) {
            jdbc.update("DELETE FROM review_votes WHERE user_id = ?", userId);
        }
        for (Long orderId : orders) {
            jdbc.update("DELETE FROM payments WHERE order_id = ?", orderId);
            jdbc.update("DELETE FROM order_items WHERE order_id = ?", orderId);
            jdbc.update("DELETE FROM orders WHERE id = ?", orderId);
        }
        for (Long productId : products) {
            jdbc.update("DELETE FROM products WHERE id = ?", productId);
        }
        for (Long userId : users) {
            jdbc.update("DELETE FROM users WHERE id = ?", userId);
        }
    }
}
