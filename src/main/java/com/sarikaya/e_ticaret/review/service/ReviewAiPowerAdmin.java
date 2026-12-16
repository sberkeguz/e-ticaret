package com.sarikaya.e_ticaret.review.service;

import com.sarikaya.e_ticaret.audit.service.AdminAudit;
import com.sarikaya.e_ticaret.review.ReviewException;
import com.sarikaya.e_ticaret.review.ai.ReviewAiPower;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Admin: yorum yapay zekâsının durumu ve özet yazarını açıp kapatma. Her değişiklik denetim kaydına yazılır. */
@Service
public class ReviewAiPowerAdmin {
    /**
     * state: servisin durumu (servis hep açık istenir). summaryOn: özet yazarı düğmesi. pendingReviews: yayında olup
     * henüz (güncel haliyle) analiz edilmemiş metinli yorum sayısı.
     */
    public record PowerStatus(ReviewAiPower.State state, boolean summaryOn, long pendingReviews) {
    }

    private static final String PENDING_SQL = """
            SELECT count(*) FROM product_reviews
             WHERE status = 'PUBLISHED' AND body IS NOT NULL
               AND (analysis_input IS DISTINCT FROM md5(rating || ':' || body) OR analysis_rerun_since IS NOT NULL)""";

    private final ReviewAiPower power;
    private final AdminAudit audit;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;

    public ReviewAiPowerAdmin(ReviewAiPower power, AdminAudit audit, JdbcTemplate jdbc,
                              PlatformTransactionManager transactionManager) {
        this.power = power;
        this.audit = audit;
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(transactionManager);
    }

    public PowerStatus status() {
        Long pending = power.enabled() ? jdbc.queryForObject(PENDING_SQL, Long.class) : Long.valueOf(0);
        return new PowerStatus(power.state(), power.summaryOn(), pending == null ? 0 : pending);
    }

    /** Kayıt yazılamazsa durum değişmez. */
    public synchronized PowerStatus set(long adminId, Boolean on) {
        if (on == null) {
            throw ReviewException.badRequest("INVALID_REQUEST", "Açma ya da kapatma isteği belirtilmeli.");
        }
        if (!power.enabled()) {
            throw ReviewException.conflict("REVIEW_AI_BUTTON_DISABLED", "Yapay zekâ düğmesi bu kurulumda kapalı.");
        }
        if (power.summaryOn() != on) {
            tx.executeWithoutResult(status -> audit.record(adminId,
                    on ? "REVIEW_AI_SUMMARY_ON" : "REVIEW_AI_SUMMARY_OFF", "REVIEW_AI", "summary", null));
            power.setSummary(on);
        }
        return status();
    }
}
