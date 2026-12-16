package com.sarikaya.e_ticaret.question;

import com.sarikaya.e_ticaret.exception.BadRequestException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Kullanıcı silinmeden önce: soru sormuş ya da soru cevaplamış kullanıcı silinemez (yorumlardaki kuralın
 * aynısı; soru ve cevabın sahibi kaybolmaz). Aksi halde silme yabancı anahtara takılıp 500 dönerdi.
 */
@Service
public class QuestionUserCleanup {
    private final JdbcTemplate jdbc;

    public QuestionUserCleanup(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void beforeUserDelete(long userId) {
        // Kullanıcı satırını kilitle: aynı anda soru gönderen bir isteğin INSERT'ü (yabancı anahtar kilidi) önce
        // biter, ardından aşağıdaki denetim o soruyu görüp 400 döner. Kilit olmasaydı silme FK'ya takılıp 500 dönerdi.
        jdbc.queryForList("SELECT id FROM users WHERE id = ? FOR UPDATE", userId);
        if (Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM product_questions WHERE user_id = ? OR answered_by = ?)",
                Boolean.class, userId, userId))) {
            throw new BadRequestException("Bu kullanıcının ürün soruları ya da cevapları olduğu için silinemez.");
        }
    }
}
