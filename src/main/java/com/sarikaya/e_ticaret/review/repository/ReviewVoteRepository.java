package com.sarikaya.e_ticaret.review.repository;

import com.sarikaya.e_ticaret.review.entity.ReviewVote;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ReviewVoteRepository extends JpaRepository<ReviewVote, ReviewVote.Id> {
    boolean existsByIdReviewIdAndIdUserId(Long reviewId, Long userId);

    long countByIdReviewId(Long reviewId);
}
