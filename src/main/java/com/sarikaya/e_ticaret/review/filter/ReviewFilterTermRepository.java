package com.sarikaya.e_ticaret.review.filter;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface ReviewFilterTermRepository extends JpaRepository<ReviewFilterTerm, Long> {
    List<ReviewFilterTerm> findAllByActiveTrue();

    /** Etkin ya da pasif, bu eşleştirme biçimindeki satır (normalized_term tekildir). */
    java.util.Optional<ReviewFilterTerm> findByNormalizedTerm(String normalizedTerm);
}
