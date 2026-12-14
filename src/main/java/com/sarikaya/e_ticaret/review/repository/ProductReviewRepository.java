package com.sarikaya.e_ticaret.review.repository;

import com.sarikaya.e_ticaret.review.entity.ProductReview;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface ProductReviewRepository extends JpaRepository<ProductReview, Long> {

    /** Kullanıcının bu üründeki aktif (DELETED olmayan) yorumu; tekil index en çok bir tane olmasını sağlar. */
    @Query("""
            select r from ProductReview r
            where r.productId = :productId and r.userId = :userId
              and r.status <> com.sarikaya.e_ticaret.review.entity.ReviewStatus.DELETED""")
    Optional<ProductReview> findActive(@Param("productId") Long productId, @Param("userId") Long userId);

    /**
     * Yorumu satır kilidiyle okur. Kilit sırası her yerde ürün → yorumdur: ürün sayılarını değiştirecek
     * işlem önce ReviewStatsService.lockStats(productId) çağırmalıdır. Oylar yalnızca bu kilidi alır.
     */
    /** Yorumun yalnızca ürün ve sahip id'leri (kilit almadan önce okunacak alanlar). */
    interface Keys {
        Long getProductId();

        Long getUserId();
    }

    /**
     * Yorumun ürün ve sahip id'lerini varlığı oturuma YÜKLEMEDEN okur. Kilit almadan önce yalnızca bu
     * kullanılmalıdır: varlık kilitten önce yüklenirse findByIdForUpdate aynı (bayat) nesneyi döndürür, durum
     * denetimi eski veriyle yapılır ve flush tüm sütunları eski değerlerle geri yazar.
     */
    @Query("select r.productId as productId, r.userId as userId from ProductReview r where r.id = :id")
    Optional<Keys> findKeysById(@Param("id") Long id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from ProductReview r where r.id = :id")
    Optional<ProductReview> findByIdForUpdate(@Param("id") Long id);

    /** Kullanıcının bir üründeki aktif yorumları, yeni olan önce (ürün sayfasındaki kendi yorum kartları). */
    @Query("""
            select r from ProductReview r
            where r.productId = :productId and r.userId = :userId
              and r.status <> com.sarikaya.e_ticaret.review.entity.ReviewStatus.DELETED
            order by r.id desc""")
    List<ProductReview> findActiveByUserAndProduct(@Param("userId") Long userId, @Param("productId") Long productId,
                                                   Limit limit);

    /** Kullanıcının aktif yorumları (Siparişlerim bağlantıları için). */
    @Query("""
            select r from ProductReview r
            where r.userId = :userId
              and r.status <> com.sarikaya.e_ticaret.review.entity.ReviewStatus.DELETED
            order by r.id""")
    List<ProductReview> findActiveByUser(@Param("userId") Long userId);
}
