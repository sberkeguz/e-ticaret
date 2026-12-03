package com.sarikaya.e_ticaret.review.entity;

import jakarta.persistence.*;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.io.Serializable;
import java.time.Instant;

/**
 * "Faydalı" oyu (tablo: review_votes). Birincil anahtar (review_id, user_id): aynı kişi aynı yoruma ikinci
 * oyu veremez. Oyu geri almak kullanıcının isteği olduğu için satır silinir.
 */
@Entity
@Table(name = "review_votes")
@Getter @NoArgsConstructor
public class ReviewVote {
    @EmbeddedId
    private Id id;

    @Column(nullable = false)
    private Instant createdAt = Instant.now();

    public ReviewVote(Long reviewId, Long userId) {
        this.id = new Id(reviewId, userId);
    }

    @Embeddable
    @Getter @NoArgsConstructor @EqualsAndHashCode
    public static class Id implements Serializable {
        @Column(name = "review_id", nullable = false)
        private Long reviewId;

        @Column(name = "user_id", nullable = false)
        private Long userId;

        public Id(Long reviewId, Long userId) {
            this.reviewId = reviewId;
            this.userId = userId;
        }
    }
}
