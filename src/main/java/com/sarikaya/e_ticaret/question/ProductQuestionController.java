package com.sarikaya.e_ticaret.question;

import com.sarikaya.e_ticaret.question.ProductQuestionService.AdminQuestion;
import com.sarikaya.e_ticaret.question.ProductQuestionService.AdminQuestionPage;
import com.sarikaya.e_ticaret.question.ProductQuestionService.AnswerRequest;
import com.sarikaya.e_ticaret.question.ProductQuestionService.Asked;
import com.sarikaya.e_ticaret.question.ProductQuestionService.OffensiveVerdictRequest;
import com.sarikaya.e_ticaret.question.ProductQuestionService.QuestionPage;
import com.sarikaya.e_ticaret.question.ProductQuestionService.QuestionRequest;
import com.sarikaya.e_ticaret.question.ProductQuestionService.RejectRequest;
import com.sarikaya.e_ticaret.user.entity.User;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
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
 * Soru-cevap uçları. Mağaza uçları (liste ve soru sorma) misafire de açıktır (SecurityConfig); admin uçları
 * "/api/admin/**" kuralıyla yalnız ADMIN'e açıktır.
 */
@RestController
public class ProductQuestionController {
    private final ProductQuestionService questions;
    private final ProductQuestionRateLimiter rateLimiter;

    public ProductQuestionController(ProductQuestionService questions, ProductQuestionRateLimiter rateLimiter) {
        this.questions = questions;
        this.rateLimiter = rateLimiter;
    }

    @GetMapping("/api/products/{productId}/questions")
    public QuestionPage list(@PathVariable long productId, @AuthenticationPrincipal User viewer,
                             @RequestParam(required = false) Integer page,
                             @RequestParam(required = false) Integer size,
                             @RequestParam(required = false) Long topic) {
        return questions.list(productId, viewer, page, size, topic);
    }

    /** Konu süzgeci: ürünün cevaplanmış sorularında geçen konular ve soru sayıları. */
    @GetMapping("/api/products/{productId}/questions/topics")
    public List<ProductQuestionService.QuestionTopicCount> topics(@PathVariable long productId,
                                                                  @AuthenticationPrincipal User viewer) {
        return questions.topics(productId, viewer);
    }

    /** Sıra: metin denetimi, ürün görünürlüğü (404), sonra hız sınırı; reddedilen istek sayaçtan düşmez. */
    @PostMapping("/api/products/{productId}/questions")
    public ResponseEntity<Asked> ask(@PathVariable long productId, @AuthenticationPrincipal User user,
                                     @RequestBody QuestionRequest request, HttpServletRequest http) {
        ProductQuestionService.validateQuestion(request == null ? null : request.question());
        questions.requireAskable(productId, user);
        rateLimiter.check(user == null ? null : user.getId(), http.getRemoteAddr());
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(questions.ask(productId, user, request.question()));
    }

    // ---- admin ----

    @GetMapping("/api/admin/questions")
    public AdminQuestionPage adminList(@RequestParam(required = false) String status,
                                       @RequestParam(required = false) Integer page,
                                       @RequestParam(required = false) Integer size) {
        return questions.adminList(status, page, size);
    }

    @GetMapping("/api/admin/questions/pending-count")
    public Map<String, Long> pendingCount() {
        return Map.of("count", questions.pendingCount());
    }

    @PutMapping("/api/admin/questions/{id}/answer")
    public AdminQuestion answer(@PathVariable long id, @AuthenticationPrincipal User admin,
                                @RequestBody AnswerRequest request) {
        return questions.answer(admin, id, request == null ? null : request.answer(),
                request == null ? null : request.version());
    }

    @PutMapping("/api/admin/questions/{id}/reject")
    public AdminQuestion reject(@PathVariable long id, @AuthenticationPrincipal User admin,
                                @RequestBody(required = false) RejectRequest request) {
        return questions.reject(admin, id, request == null ? null : request.version());
    }

    /** "Küfür var / yok" kararı: yalnızca yapay zekânın eğitimi için saklanır, sorunun durumu değişmez. */
    @PutMapping("/api/admin/questions/{id}/offensive-verdict")
    public AdminQuestion offensiveVerdict(@PathVariable long id, @AuthenticationPrincipal User admin,
                                          @RequestBody OffensiveVerdictRequest request) {
        return questions.setOffensiveVerdict(admin, id, request == null ? null : request.offensive());
    }
}
