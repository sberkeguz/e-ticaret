package com.sarikaya.e_ticaret.review.controller;

import com.sarikaya.e_ticaret.review.dto.MyReviewStatus;
import com.sarikaya.e_ticaret.review.dto.OwnReview;
import com.sarikaya.e_ticaret.review.dto.ReviewMeResponse;
import com.sarikaya.e_ticaret.review.dto.ReviewPage;
import com.sarikaya.e_ticaret.review.dto.ReviewRequest;
import com.sarikaya.e_ticaret.review.dto.ReviewSummaryResponse;
import com.sarikaya.e_ticaret.review.dto.VoteResponse;
import com.sarikaya.e_ticaret.review.service.ReviewInput;
import com.sarikaya.e_ticaret.review.service.ReviewQueryService;
import com.sarikaya.e_ticaret.review.service.ReviewRateLimiter;
import com.sarikaya.e_ticaret.review.service.ReviewService;
import com.sarikaya.e_ticaret.review.service.ReviewVoteService;
import com.sarikaya.e_ticaret.user.entity.Role;
import com.sarikaya.e_ticaret.user.entity.User;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * Mağaza yorum uçları. Özet ve liste misafire açıktır (SecurityConfig'te yalnızca GET); oturum varsa mine ve
 * votedByMe doldurulur. Misafirde {@code viewer} null'dır. Diğer uçlar giriş ister.
 * <p>
 * Yazma ve düzenlemede önce gövde denetlenir (geçersiz istek hız sınırından düşmez), sonra hız sınırı
 * (dakikada 5), sonra transaction'lı servis çalışır.
 */
@RestController
public class ReviewController {
    private final ReviewQueryService queries;
    private final ReviewService reviews;
    private final ReviewVoteService votes;
    private final ReviewRateLimiter rateLimiter;

    public ReviewController(ReviewQueryService queries, ReviewService reviews, ReviewVoteService votes,
                            ReviewRateLimiter rateLimiter) {
        this.queries = queries;
        this.reviews = reviews;
        this.votes = votes;
        this.rateLimiter = rateLimiter;
    }

    @GetMapping("/api/products/{productId}/reviews/summary")
    public ReviewSummaryResponse summary(@PathVariable long productId, @AuthenticationPrincipal User viewer) {
        return queries.summary(productId, isAdmin(viewer));
    }

    @GetMapping("/api/products/{productId}/reviews")
    public ReviewPage list(@PathVariable long productId,
                           @AuthenticationPrincipal User viewer,
                           @RequestParam(required = false) String sort,
                           @RequestParam(required = false) Integer star,
                           @RequestParam(required = false) Long topic,
                           @RequestParam(required = false) String cursor,
                           @RequestParam(required = false) Integer size) {
        return queries.list(productId, isAdmin(viewer), viewer == null ? null : viewer.getId(), sort, star, topic,
                cursor, size);
    }

    /** Mağaza konu süzgeci: ürünün yorumlarında geçen açık konular ve yorum sayıları. Müşteri konu atayamaz. */
    @GetMapping("/api/products/{productId}/reviews/topics")
    public java.util.List<ReviewQueryService.ReviewTopicCount> topics(@PathVariable long productId,
                                                                      @AuthenticationPrincipal User viewer) {
        return queries.topics(productId, isAdmin(viewer));
    }

    @GetMapping("/api/products/{productId}/reviews/me")
    public ReviewMeResponse me(@PathVariable long productId, @AuthenticationPrincipal User user) {
        return reviews.me(user, productId);
    }

    @PostMapping("/api/products/{productId}/reviews")
    public ResponseEntity<OwnReview> create(@PathVariable long productId, @AuthenticationPrincipal User user,
                                            @RequestBody ReviewRequest request) {
        ReviewInput input = ReviewInput.of(request);
        rateLimiter.check(user.getId(), ReviewRateLimiter.Action.WRITE);
        return ResponseEntity.status(HttpStatus.CREATED).body(reviews.create(user, productId, input));
    }

    @PutMapping("/api/reviews/{reviewId}")
    public OwnReview update(@PathVariable long reviewId, @AuthenticationPrincipal User user,
                            @RequestBody ReviewRequest request) {
        ReviewInput input = ReviewInput.of(request);
        rateLimiter.check(user.getId(), ReviewRateLimiter.Action.WRITE);
        return reviews.update(user, reviewId, input);
    }

    @DeleteMapping("/api/reviews/{reviewId}")
    public ResponseEntity<Void> delete(@PathVariable long reviewId, @AuthenticationPrincipal User user) {
        reviews.delete(user, reviewId);
        return ResponseEntity.noContent().build();
    }

    /** Faydalı oyu verir; zaten verilmişse değişmez. Hız sınırı dakikada 30 (oy verme ve geri alma birlikte). */
    @PutMapping("/api/reviews/{reviewId}/vote")
    public VoteResponse vote(@PathVariable long reviewId, @AuthenticationPrincipal User user) {
        rateLimiter.check(user.getId(), ReviewRateLimiter.Action.VOTE);
        return votes.vote(user, reviewId, true);
    }

    /** Faydalı oyunu geri alır; oy yoksa değişmez. */
    @DeleteMapping("/api/reviews/{reviewId}/vote")
    public VoteResponse unvote(@PathVariable long reviewId, @AuthenticationPrincipal User user) {
        rateLimiter.check(user.getId(), ReviewRateLimiter.Action.VOTE);
        return votes.vote(user, reviewId, false);
    }

    @GetMapping("/api/reviews/mine")
    public List<MyReviewStatus> mine(@AuthenticationPrincipal User user) {
        return reviews.mine(user);
    }

    static boolean isAdmin(User user) {
        return user != null && user.getRole() == Role.ADMIN;
    }
}
