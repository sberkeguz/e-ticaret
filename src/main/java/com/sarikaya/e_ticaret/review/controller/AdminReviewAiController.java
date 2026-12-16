package com.sarikaya.e_ticaret.review.controller;

import com.sarikaya.e_ticaret.review.service.ReviewAiAdmin;
import com.sarikaya.e_ticaret.review.service.ReviewAiPowerAdmin;
import com.sarikaya.e_ticaret.user.entity.User;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * Admin: yorum yapay zekâsı (çelişki kuyruğu, konu yönetimi, yorum konusunu düzeltme). Yetki SecurityConfig'teki
 * "/api/admin/**" kuralından gelir. Yanıtlarda yorumcu kimliği yoktur.
 */
@RestController
public class AdminReviewAiController {
    private final ReviewAiAdmin admin;
    private final ReviewAiPowerAdmin power;

    public AdminReviewAiController(ReviewAiAdmin admin, ReviewAiPowerAdmin power) {
        this.admin = admin;
        this.power = power;
    }

    public record PowerRequest(Boolean on) {
    }

    public record DecisionRequest(String decision, String inputHash) {
    }

    public record TopicsRequest(List<Long> topicIds, String inputHash) {
    }

    public record RenameRequest(String name) {
    }

    public record MergeRequest(Long targetId) {
    }

    /** Yapay zekâ servisinin durumu, özet yazarı düğmesi ve analiz bekleyen yorum sayısı. */
    @GetMapping("/api/admin/review-ai/power")
    public ReviewAiPowerAdmin.PowerStatus power() {
        return power.status();
    }

    @PostMapping("/api/admin/review-ai/power")
    public ReviewAiPowerAdmin.PowerStatus setPower(@AuthenticationPrincipal User user, @RequestBody PowerRequest request) {
        return power.set(user.getId(), request.on());
    }

    @GetMapping("/api/admin/review-ai/mismatches")
    public ReviewAiAdmin.MismatchPage mismatches(@RequestParam(required = false) String state,
                                                 @RequestParam(required = false) Integer page,
                                                 @RequestParam(required = false) Integer size) {
        return admin.mismatches(state, page, size);
    }

    @GetMapping("/api/admin/review-ai/mismatches/count")
    public Map<String, Long> queueCount() {
        return Map.of("count", admin.queueCount());
    }

    @PostMapping("/api/admin/review-ai/mismatches/{reviewId}")
    public ReviewAiAdmin.ReviewAnalysis decide(@PathVariable long reviewId, @AuthenticationPrincipal User user,
                                               @RequestBody DecisionRequest request) {
        return admin.decide(user.getId(), reviewId, request.decision(), request.inputHash());
    }

    @GetMapping("/api/admin/review-ai/reviews/{reviewId}")
    public ReviewAiAdmin.ReviewAnalysis analysis(@PathVariable long reviewId) {
        return admin.analysis(reviewId);
    }

    @PutMapping("/api/admin/review-ai/reviews/{reviewId}/topics")
    public ReviewAiAdmin.ReviewAnalysis setTopics(@PathVariable long reviewId, @AuthenticationPrincipal User user,
                                                  @RequestBody TopicsRequest request) {
        return admin.setTopics(user.getId(), reviewId, request.topicIds(), request.inputHash());
    }

    @GetMapping("/api/admin/review-ai/topics")
    public List<ReviewAiAdmin.Topic> topics() {
        return admin.topics();
    }

    @PostMapping("/api/admin/review-ai/topics/{topicId}/rename")
    public ReviewAiAdmin.Topic rename(@PathVariable long topicId, @AuthenticationPrincipal User user,
                                      @RequestBody RenameRequest request) {
        return admin.rename(user.getId(), topicId, request.name());
    }

    @PostMapping("/api/admin/review-ai/topics/{topicId}/close")
    public ReviewAiAdmin.Topic close(@PathVariable long topicId, @AuthenticationPrincipal User user) {
        return admin.close(user.getId(), topicId);
    }

    @PostMapping("/api/admin/review-ai/topics/{topicId}/merge")
    public ReviewAiAdmin.Topic merge(@PathVariable long topicId, @AuthenticationPrincipal User user,
                                     @RequestBody MergeRequest request) {
        return admin.merge(user.getId(), topicId, request.targetId());
    }

    @PostMapping("/api/admin/review-ai/topics/{topicId}/approve")
    public ReviewAiAdmin.Topic approve(@PathVariable long topicId, @AuthenticationPrincipal User user) {
        return admin.approve(user.getId(), topicId);
    }

    @PostMapping("/api/admin/review-ai/topics/{topicId}/reject")
    public ReviewAiAdmin.Topic reject(@PathVariable long topicId, @AuthenticationPrincipal User user) {
        return admin.reject(user.getId(), topicId);
    }
}
