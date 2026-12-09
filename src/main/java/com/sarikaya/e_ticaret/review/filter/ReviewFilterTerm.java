package com.sarikaya.e_ticaret.review.filter;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/**
 * Yasaklı kelime listesinin bir satırı (tablo: review_filter_terms). Liste admin ekranından güncellenir,
 * kod değişmez. normalized_term, term'in TextNormalizer.normalizeTerm sonucudur ve tekildir.
 */
@Entity
@Table(name = "review_filter_terms")
@Getter @Setter @NoArgsConstructor
public class ReviewFilterTerm {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 100)
    private String term;

    @Column(nullable = false, length = 50, unique = true)
    private String normalizedTerm;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 10)
    private MatchType matchType;

    @Column(nullable = false)
    private boolean active = true;
    /** Kesin küfür: eşleşen yorum yöneticiye sorulmadan reddedilir (sahip kararı 2026-12-09). */
    @Column(nullable = false)
    private boolean severe = false;

    @Column(nullable = false)
    private Instant createdAt = Instant.now();

    /** Ekleyen admin; başlangıç listesinde null. */
    private Long createdBy;

    public ReviewFilterTerm(String term, String normalizedTerm, MatchType matchType) {
        this.term = term;
        this.normalizedTerm = normalizedTerm;
        this.matchType = matchType;
    }
}
