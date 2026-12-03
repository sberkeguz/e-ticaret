package com.sarikaya.e_ticaret.review.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;

/**
 * Yorum düzenlenmeden hemen önceki sürümü (tablo: product_review_revisions). Düzenleme eski metni yok
 * etmesin diye yazılır; yalnızca eklenir.
 */
@Entity
@Table(name = "product_review_revisions")
@Getter @Setter @NoArgsConstructor
public class ProductReviewRevision {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private Long reviewId;

    @JdbcTypeCode(SqlTypes.SMALLINT)
    @Column(nullable = false)
    private int rating;

    @Column(columnDefinition = "text")
    private String body;

    @Column(nullable = false, length = 130)
    private String displayName;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 10)
    private NameDisplay displayNameMode;

    /** Eski sürümün o andaki durumu. */
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 12)
    private ReviewStatus status;

    /** Eski sürümün yazıldığı an (ilk yazım ya da önceki düzenleme). */
    @Column(nullable = false)
    private Instant writtenAt;

    /** Bu sürümün yerine yenisinin yazıldığı an. */
    @Column(nullable = false)
    private Instant replacedAt = Instant.now();
}
