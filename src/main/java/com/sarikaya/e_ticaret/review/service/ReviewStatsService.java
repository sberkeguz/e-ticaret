package com.sarikaya.e_ticaret.review.service;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Ürün başına yorum sayıları ve ürün kilidi.
 * <p>
 * Yorum sayılarını değiştirecek her işlem aynı transaction içinde şu sırayı izler:
 * <ol>
 *   <li>{@link #lockStats}: ürün satırını kilitle (kilit sırası her yerde ürün → yorum).</li>
 *   <li>Yorumu ekle/değiştir.</li>
 *   <li>{@link #recompute}: sayıları ürünün PUBLISHED yorumlarından baştan hesapla.</li>
 * </ol>
 * Sayaç artırılıp azaltılmadığı için kayma olmaz; bir kayma olsa bile sonraki hesaplama düzeltir.
 * İki metot da çağıranın transaction'ı içinde çalışır (MANDATORY): transaction yoksa hata verir,
 * çünkü kilit transaction bitince bırakılır.
 */
@Service
public class ReviewStatsService {

    /**
     * Yorumun puanı ortalamaya ve yıldız dağılımına girer mi. Girmez yalnızca: çelişki kararı "EXCLUDED" (eski kayıt; 2026-12-05
     * sonrası üretilmez) ya da "ADMIN_MISMATCH" VE karar yorumun şu anki (puan, metin) çiftine ait. Yorum düzenlenince
     * karar eskir ve yorum yeniden sayılır. Metinsiz yorumda imza NULL olur; coalesce ile "sayılır".
     * Yorum yayında kalır, metni özete ve metin sayısına girer; yalnız yıldızı sayılmaz.
     */
    public static final String COUNTED_SQL = """
            NOT coalesce(mismatch_state IN ('EXCLUDED', 'ADMIN_MISMATCH')
                         AND analysis_input = md5(rating || ':' || body), false)""";

    // Yayındaki metinli yorumların (id, puan, metin) özeti; değişirse content_version bir artar.
    // Boş küme md5('') olur, tablodaki varsayılanla aynı.
    private static final String RECOMPUTE_SQL = """
            UPDATE product_review_stats s
               SET rating_count = a.rating_count,
                   rating_sum = a.rating_sum,
                   text_count = a.text_count,
                   count_1 = a.count_1, count_2 = a.count_2, count_3 = a.count_3,
                   count_4 = a.count_4, count_5 = a.count_5,
                   content_version = CASE WHEN s.content_fingerprint = a.fingerprint
                                          THEN s.content_version ELSE s.content_version + 1 END,
                   content_changed_at = CASE WHEN s.content_fingerprint = a.fingerprint
                                             THEN s.content_changed_at ELSE now() END,
                   content_pending_since = CASE WHEN s.content_fingerprint = a.fingerprint
                                                THEN s.content_pending_since
                                                ELSE coalesce(s.content_pending_since, now()) END,
                   content_fingerprint = a.fingerprint,
                   updated_at = now()
              FROM (SELECT count(*) FILTER (WHERE counted) AS rating_count,
                           coalesce(sum(rating) FILTER (WHERE counted), 0) AS rating_sum,
                           count(body) AS text_count,
                           count(*) FILTER (WHERE counted AND rating = 1) AS count_1,
                           count(*) FILTER (WHERE counted AND rating = 2) AS count_2,
                           count(*) FILTER (WHERE counted AND rating = 3) AS count_3,
                           count(*) FILTER (WHERE counted AND rating = 4) AS count_4,
                           count(*) FILTER (WHERE counted AND rating = 5) AS count_5,
                           md5(coalesce(string_agg(id || ':' || rating || ':' || md5(body), ',' ORDER BY id)
                                        FILTER (WHERE body IS NOT NULL), '')) AS fingerprint
                      FROM (SELECT id, rating, body, %s AS counted
                              FROM product_reviews
                             WHERE product_id = ? AND status = 'PUBLISHED') r) a
             WHERE s.product_id = ?""".formatted(COUNTED_SQL);

    private final JdbcTemplate jdbc;

    @PersistenceContext
    private EntityManager entityManager;

    public ReviewStatsService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Ürünün sayı satırını yoksa açar ve satır kilidiyle okur. Aynı ürüne yazan ikinci işlem, birincisi
     * commit/rollback olana kadar burada bekler.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void lockStats(long productId) {
        jdbc.update("INSERT INTO product_review_stats (product_id) VALUES (?) ON CONFLICT (product_id) DO NOTHING",
                productId);
        jdbc.queryForObject("SELECT product_id FROM product_review_stats WHERE product_id = ? FOR UPDATE",
                Long.class, productId);
    }

    /**
     * Sayıları ürünün PUBLISHED yorumlarından baştan hesaplar. Önce JPA'da bekleyen değişiklikler veritabanına
     * yazılır (flush); yoksa aynı transaction'da kaydedilen yorum sayılmazdı. Önceden {@link #lockStats}
     * çağrılmamışsa (satır yoksa) IllegalStateException.
     * <p>
     * Güncelleme SQL ile yapılır: aynı transaction'da daha önce yüklenmiş bir ProductReviewStats entity'si
     * eski değerleri gösterir; yeni sayılar gerekiyorsa entity yenilenmeli ya da sonradan okunmalıdır.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void recompute(long productId) {
        entityManager.flush();
        int updated = jdbc.update(RECOMPUTE_SQL, productId, productId);
        if (updated != 1) {
            throw new IllegalStateException("Yorum sayıları kilitlenmeden yeniden hesaplanamaz: önce lockStats çağrılmalı.");
        }
    }
}
