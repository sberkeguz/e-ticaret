package com.sarikaya.e_ticaret.review.service;

import com.sarikaya.e_ticaret.audit.service.AdminAudit;
import com.sarikaya.e_ticaret.review.ReviewException;
import com.sarikaya.e_ticaret.review.dto.admin.FilterTermResponse;
import com.sarikaya.e_ticaret.review.filter.FilterTermsCache;
import com.sarikaya.e_ticaret.review.filter.MatchType;
import com.sarikaya.e_ticaret.review.filter.ReviewFilterTerm;
import com.sarikaya.e_ticaret.review.filter.ReviewFilterTermRepository;
import com.sarikaya.e_ticaret.review.filter.TextNormalizer;
import com.sarikaya.e_ticaret.shipment.messaging.SafeText;
import com.sarikaya.e_ticaret.user.entity.User;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * Yasaklı kelime listesinin admin yönetimi (kod değiştirmeden). Silme yumuşaktır (active=false); aynı kelime
 * yeniden eklenirse eski satır yeni eşleşme biçimiyle etkinleşir. Her değişiklik AdminAudit'e yazılır (kelimenin
 * kendisi değil, yalnızca eşleşme biçimi) ve işlem tamamlanınca filtre önbelleği temizlenir; yeni liste bir
 * sonraki yorumda geçerli olur. "Kesin küfür" (severe) işaretli kelime yorumu yöneticiye sormadan reddettirir;
 * işaret eklerken verilebilir ve sonradan değiştirilebilir.
 */
@Service
public class FilterTermAdmin {
    static final String TARGET_TYPE = "REVIEW_FILTER_TERM";
    static final int MAX_TERM = 100;

    private final ReviewFilterTermRepository terms;
    private final FilterTermsCache cache;
    private final AdminAudit audit;

    public FilterTermAdmin(ReviewFilterTermRepository terms, FilterTermsCache cache, AdminAudit audit) {
        this.terms = terms;
        this.cache = cache;
        this.audit = audit;
    }

    @Transactional(readOnly = true)
    public List<FilterTermResponse> list() {
        return terms.findAllByActiveTrue().stream()
                .sorted(Comparator.comparing(ReviewFilterTerm::getNormalizedTerm))
                .map(FilterTermAdmin::response)
                .toList();
    }

    @Transactional
    public FilterTermResponse add(User admin, String rawTerm, MatchType requestedType) {
        return add(admin, rawTerm, requestedType, false);
    }

    @Transactional
    public FilterTermResponse add(User admin, String rawTerm, MatchType requestedType, boolean severe) {
        MatchType type = requestedType == null ? MatchType.WORD : requestedType;
        if (rawTerm == null || !SafeText.isSafe(rawTerm) || rawTerm.strip().length() > MAX_TERM) {
            throw invalidTerm();
        }
        String term = rawTerm.strip();
        String normalized = TextNormalizer.normalizeTerm(term, type);
        if (normalized == null) {
            throw invalidTerm();
        }
        ReviewFilterTerm row = terms.findByNormalizedTerm(normalized).orElse(null);
        if (row != null && row.isActive()) {
            throw exists();
        }
        if (row == null) {
            row = new ReviewFilterTerm(term, normalized, type);
            row.setSevere(severe);
        } else {
            row.setSevere(severe);
            row.setTerm(term);
            row.setMatchType(type);
            row.setActive(true);
            row.setCreatedAt(Instant.now());
        }
        row.setCreatedBy(admin.getId());
        try {
            row = terms.saveAndFlush(row);
        } catch (DataIntegrityViolationException e) {
            throw exists();
        }
        audit.record(admin.getId(), "REVIEW_FILTER_TERM_ADD", TARGET_TYPE, String.valueOf(row.getId()),
                Map.of("matchType", type.name(), "severe", severe));
        cache.invalidateAfterCommit();
        return response(row);
    }

    @Transactional
    public void remove(User admin, long id) {
        ReviewFilterTerm row = terms.findById(id).filter(ReviewFilterTerm::isActive)
                .orElseThrow(() -> new ReviewException(HttpStatus.NOT_FOUND, "FILTER_TERM_NOT_FOUND",
                        "Kelime bulunamadı."));
        row.setActive(false);
        audit.record(admin.getId(), "REVIEW_FILTER_TERM_REMOVE", TARGET_TYPE, String.valueOf(id),
                Map.of("matchType", row.getMatchType().name()));
        cache.invalidateAfterCommit();
    }

    /** Etkin kelimenin "kesin küfür" işaretini değiştirir. Daha önce kaydedilmiş yorumlara dokunmaz. */
    @Transactional
    public FilterTermResponse setSevere(User admin, long id, boolean severe) {
        ReviewFilterTerm row = terms.findById(id).filter(ReviewFilterTerm::isActive)
                .orElseThrow(() -> new ReviewException(HttpStatus.NOT_FOUND, "FILTER_TERM_NOT_FOUND",
                        "Kelime bulunamadı."));
        if (row.isSevere() != severe) {
            row.setSevere(severe);
            audit.record(admin.getId(), "REVIEW_FILTER_TERM_SEVERE", TARGET_TYPE, String.valueOf(id),
                    Map.of("severe", severe));
            cache.invalidateAfterCommit();
        }
        return response(row);
    }

    private static FilterTermResponse response(ReviewFilterTerm row) {
        return new FilterTermResponse(row.getId(), row.getTerm(), row.getNormalizedTerm(), row.getMatchType().name(),
                row.isActive(), row.isSevere(), row.getCreatedAt());
    }

    private static ReviewException invalidTerm() {
        return ReviewException.badRequest("INVALID_FILTER_TERM",
                "Kelime yalnızca Latin harflerinden oluşan tek bir kelime olmalıdır (2–50 harf).");
    }

    private static ReviewException exists() {
        return ReviewException.conflict("FILTER_TERM_EXISTS", "Bu kelime listede zaten var.");
    }
}
