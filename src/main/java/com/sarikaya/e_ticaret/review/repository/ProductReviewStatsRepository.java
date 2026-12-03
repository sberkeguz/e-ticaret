package com.sarikaya.e_ticaret.review.repository;

import com.sarikaya.e_ticaret.review.entity.ProductReviewStats;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;

/** Yalnızca okuma; sayıları ReviewStatsService yazar. */
public interface ProductReviewStatsRepository extends JpaRepository<ProductReviewStats, Long> {
    /** Ürün kartları için toplu okuma (ürün başına ayrı sorgu yok). */
    List<ProductReviewStats> findAllByProductIdIn(Collection<Long> productIds);
}
