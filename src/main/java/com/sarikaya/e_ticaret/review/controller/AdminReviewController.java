package com.sarikaya.e_ticaret.review.controller;

import com.sarikaya.e_ticaret.review.ReviewException;
import com.sarikaya.e_ticaret.review.dto.admin.AdminReviewItem;
import com.sarikaya.e_ticaret.review.dto.admin.AdminReviewPage;
import com.sarikaya.e_ticaret.review.dto.admin.FilterTermRequest;
import com.sarikaya.e_ticaret.review.dto.admin.FilterTermResponse;
import com.sarikaya.e_ticaret.review.dto.admin.FilterTermSevereRequest;
import com.sarikaya.e_ticaret.review.dto.admin.HideRequest;
import com.sarikaya.e_ticaret.review.dto.admin.PendingCount;
import com.sarikaya.e_ticaret.review.dto.admin.PublishRequest;
import com.sarikaya.e_ticaret.review.dto.admin.RejectRequest;
import com.sarikaya.e_ticaret.review.service.FilterTermAdmin;
import com.sarikaya.e_ticaret.review.service.ReviewModeration;
import com.sarikaya.e_ticaret.user.entity.User;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * Admin yorum moderasyonu ve yasaklı kelime yönetimi. Yetki SecurityConfig'teki "/api/admin/**" kuralından gelir
 * (ADMIN değilse kodlu 403 ACCESS_DENIED). Yanıtlarda yorumcunun gerçek kimliği vardır; bu uçlar mağazaya açık
 * değildir.
 */
@RestController
public class AdminReviewController {
    private final ReviewModeration moderation;
    private final FilterTermAdmin filterTerms;

    public AdminReviewController(ReviewModeration moderation, FilterTermAdmin filterTerms) {
        this.moderation = moderation;
        this.filterTerms = filterTerms;
    }

    @GetMapping("/api/admin/reviews")
    public AdminReviewPage list(@RequestParam(required = false) String status,
                                @RequestParam(required = false) Long productId,
                                @RequestParam(required = false) Integer rating,
                                @RequestParam(required = false) String from,
                                @RequestParam(required = false) String to,
                                @RequestParam(required = false) Integer page,
                                @RequestParam(required = false) Integer size) {
        return moderation.list(status, productId, rating, from, to, page, size);
    }

    @GetMapping("/api/admin/reviews/pending-count")
    public PendingCount pendingCount() {
        return new PendingCount(moderation.pendingCount());
    }

    @PostMapping("/api/admin/reviews/{reviewId}/hide")
    public AdminReviewItem hide(@PathVariable long reviewId, @AuthenticationPrincipal User admin,
                                @RequestBody HideRequest request) {
        return moderation.hide(admin, reviewId, request.note());
    }

    @PostMapping("/api/admin/reviews/{reviewId}/restore")
    public AdminReviewItem restore(@PathVariable long reviewId, @AuthenticationPrincipal User admin) {
        return moderation.restore(admin, reviewId);
    }

    @PostMapping("/api/admin/reviews/{reviewId}/publish")
    public AdminReviewItem publish(@PathVariable long reviewId, @AuthenticationPrincipal User admin,
                                   @RequestBody PublishRequest request) {
        return moderation.publish(admin, reviewId, request.expectedUpdatedAt());
    }

    @PostMapping("/api/admin/reviews/{reviewId}/reject")
    public AdminReviewItem reject(@PathVariable long reviewId, @AuthenticationPrincipal User admin,
                                  @RequestBody RejectRequest request) {
        return moderation.reject(admin, reviewId, request.reason(), request.reasons(), request.expectedUpdatedAt());
    }

    @GetMapping("/api/admin/review-filter-terms")
    public List<FilterTermResponse> terms() {
        return filterTerms.list();
    }

    @PostMapping("/api/admin/review-filter-terms")
    public ResponseEntity<FilterTermResponse> addTerm(@AuthenticationPrincipal User admin,
                                                      @RequestBody FilterTermRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(filterTerms.add(admin, request.term(), request.matchType(),
                Boolean.TRUE.equals(request.severe())));
    }

    @PatchMapping("/api/admin/review-filter-terms/{termId}")
    public FilterTermResponse setTermSevere(@PathVariable long termId, @AuthenticationPrincipal User admin,
                                            @RequestBody FilterTermSevereRequest request) {
        if (request == null || request.severe() == null) {
            throw ReviewException.badRequest("INVALID_SEVERE", "Kesin küfür işareti (severe) zorunludur.");
        }
        return filterTerms.setSevere(admin, termId, request.severe());
    }

    @DeleteMapping("/api/admin/review-filter-terms/{termId}")
    public ResponseEntity<Void> removeTerm(@PathVariable long termId, @AuthenticationPrincipal User admin) {
        filterTerms.remove(admin, termId);
        return ResponseEntity.noContent().build();
    }
}
