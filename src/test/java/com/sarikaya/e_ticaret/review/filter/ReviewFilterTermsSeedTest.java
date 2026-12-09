package com.sarikaya.e_ticaret.review.filter;

import com.sarikaya.e_ticaret.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** V24: kelime tablosu, başlangıç listesi ve uygulamadaki filtrenin bu listeyle çalışması. */
@IntegrationTest
class ReviewFilterTermsSeedTest {
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ReviewContentFilter filter;

    @Test
    void seededNormalizedTermsMatchTheJavaNormalizer() {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT term, normalized_term, match_type FROM review_filter_terms");

        assertTrue(rows.size() >= 15, "başlangıç listesi: " + rows.size());
        for (Map<String, Object> row : rows) {
            MatchType type = MatchType.valueOf((String) row.get("match_type"));
            assertEquals(TextNormalizer.normalizeTerm((String) row.get("term"), type), row.get("normalized_term"),
                    "satır " + rows.indexOf(row));
        }
    }

    @Test
    void appFilterUsesTheSeededList() {
        assertEquals(Set.of(FilterReason.PROFANITY), filter.check("Satıcı s.a.l.a.k gibi davrandı.")); // hafif: incelemeye
        assertEquals(Set.of(FilterReason.PROFANITY_SEVERE), filter.check("Satıcı tam bir o.r.o.s.p.u")); // V39: kesin
        assertEquals(Set.of(), filter.check("Domatesler taze, salatalık da çok güzeldi. Şikayetim yok."));
    }

    @Test
    void seededPicIsCaughtOnlyWithItsTurkishLetter() {
        // V39: piç "kesin küfür" işaretli (sorulmadan ret).
        assertEquals(Set.of(FilterReason.PROFANITY_SEVERE), filter.check("Satıcı tam bir PİÇ"));
        assertEquals(Set.of(FilterReason.PROFANITY_SEVERE), filter.check("Satıcı tam bir piç"));
        assertEquals(Set.of(), filter.check("PIC microcontroller kartı sorunsuz çalıştı"));
        assertEquals(Set.of(), filter.check("Ürünün pic'ini yükledim, bakabilirsiniz"));
    }

    @Test
    void tableRejectsDuplicatesAndInvalidTerms() {
        assertThrows(DataIntegrityViolationException.class, () -> jdbc.update("""
                INSERT INTO review_filter_terms (term, normalized_term, match_type) VALUES ('SALAK', 'salak', 'PREFIX')"""));
        assertThrows(DataIntegrityViolationException.class, () -> jdbc.update("""
                INSERT INTO review_filter_terms (term, normalized_term, match_type) VALUES ('iki kelime', 'iki kelime', 'WORD')"""));
        assertThrows(DataIntegrityViolationException.class, () -> jdbc.update("""
                INSERT INTO review_filter_terms (term, normalized_term, match_type) VALUES ('deneme', 'deneme', 'CONTAINS')"""));
    }
}
