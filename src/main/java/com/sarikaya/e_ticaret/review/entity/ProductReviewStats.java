package com.sarikaya.e_ticaret.review.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.Immutable;

import java.time.Instant;

/**
 * Ürün başına yorum sayıları (tablo: product_review_stats). Satır aynı zamanda ürün başına kilittir: her
 * yorum yazma/moderasyon işlemi önce bu satırı FOR UPDATE ile kilitler (bkz. ReviewStatsService).
 * <p>
 * Sayılar yalnızca ReviewStatsService.recompute ile, ürünün PUBLISHED yorumlarından baştan hesaplanarak
 * yazılır. Bu yüzden entity salt okunurdur (@Immutable): JPA üzerinden yanlışlıkla güncellenemez.
 */
@Entity
@Table(name = "product_review_stats")
@Immutable
@Getter @NoArgsConstructor
public class ProductReviewStats {
    @Id
    private Long productId;

    /** Yayındaki tüm puanlar ("Değerlendirme" sayısı). */
    @Column(nullable = false)
    private int ratingCount;

    @Column(nullable = false)
    private long ratingSum;

    /** Yayındaki metinli yorumlar ("Yorum" sayısı). */
    @Column(nullable = false)
    private int textCount;

    @Column(name = "count_1", nullable = false)
    private int count1;
    @Column(name = "count_2", nullable = false)
    private int count2;
    @Column(name = "count_3", nullable = false)
    private int count3;
    @Column(name = "count_4", nullable = false)
    private int count4;
    @Column(name = "count_5", nullable = false)
    private int count5;

    /** Yayındaki metinli yorum kümesi (id, puan, metin) her değiştiğinde bir artar. */
    @Column(nullable = false)
    private long contentVersion;

    /** Yayındaki metinli yorum kümesinin özeti (md5); değişimi anlamak için. */
    @Column(nullable = false, length = 32)
    private String contentFingerprint;

    private Instant contentChangedAt;

    /** Yapay zekâ özeti için en son istenen contentVersion (0: hiç istenmedi). */
    @Column(nullable = false)
    private long summaryRequestedVersion;

    private Instant summaryRequestedAt;

    @Column(nullable = false)
    private Instant updatedAt;
}
