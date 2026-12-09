package com.sarikaya.e_ticaret.review.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;

/**
 * Bir ürün yorumu (tablo: product_reviews). Bir kullanıcının bir üründe en çok bir "aktif" (DELETED olmayan)
 * yorumu olur; bunu veritabanındaki kısmi tekil index sağlar. Satırlar fiziksel olarak silinmez.
 * <p>
 * Ürün ve kullanıcı yalnızca id olarak tutulur: yorum okunurken kullanıcı satırı yüklenmez, mağazaya
 * yalnızca kayıt anında hesaplanan {@code displayName} gider.
 */
@Entity
@Table(name = "product_reviews")
@Getter @Setter @NoArgsConstructor
public class ProductReview {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private Long productId;

    @Column(nullable = false)
    private Long userId;

    @JdbcTypeCode(SqlTypes.SMALLINT)
    @Column(nullable = false)
    private int rating;

    /** Metin isteğe bağlı; varsa 10–2000 karakter (veritabanı da denetler). */
    @Column(columnDefinition = "text")
    private String body;

    @Column(nullable = false, length = 130)
    private String displayName;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 10)
    private NameDisplay displayNameMode;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 12)
    private ReviewStatus status;

    /** Filtrenin yakaladığı sebep kodları, virgülle ayrılmış (ör. "LINK,CONTACT"); yakalanan metin değil. */
    @Column(length = 200)
    private String filterReasons;

    /** İlk (sıradaki en önemli) ret sebebi; eski alan, rejectReasons ile birlikte yazılır. */
    @Enumerated(EnumType.STRING)
    @Column(length = 20)
    private RejectReason rejectReason;

    /** Bütün ret sebepleri, virgülle ayrılmış ve enum sırasında (ör. "LINK,INAPPROPRIATE"). */
    @Column(length = 60)
    private String rejectReasons;

    /** Ret sebeplerini yazar (boş/null ise ikisini de temizler). */
    public void setRejectReasonsFrom(java.util.Collection<RejectReason> reasons) {
        java.util.List<RejectReason> sorted = reasons == null ? java.util.List.of()
                : reasons.stream().filter(java.util.Objects::nonNull).distinct().sorted().toList();
        this.rejectReason = sorted.isEmpty() ? null : sorted.getFirst();
        this.rejectReasons = sorted.isEmpty() ? null
                : sorted.stream().map(Enum::name).collect(java.util.stream.Collectors.joining(","));
    }

    /** Admin'in gizleme notu; yalnızca admin ekranında görünür. */
    @Column(length = 500)
    private String hideNote;

    @Column(nullable = false)
    private int helpfulCount;

    @Column(nullable = false)
    private Instant createdAt = Instant.now();

    @Column(nullable = false)
    private Instant updatedAt = createdAt;

    private Instant editedAt;
    private Instant publishedAt;
    private Instant moderatedAt;
    private Long moderatedBy;
    private Instant deletedAt;
}
