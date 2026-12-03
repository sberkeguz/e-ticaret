package com.sarikaya.e_ticaret.review.repository;

import com.sarikaya.e_ticaret.review.entity.ProductReviewRevision;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface ProductReviewRevisionRepository extends JpaRepository<ProductReviewRevision, Long> {
    List<ProductReviewRevision> findAllByReviewIdOrderByIdAsc(Long reviewId);
}
