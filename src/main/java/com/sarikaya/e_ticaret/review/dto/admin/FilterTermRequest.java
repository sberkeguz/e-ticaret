package com.sarikaya.e_ticaret.review.dto.admin;

import com.sarikaya.e_ticaret.review.filter.MatchType;

/** Yeni yasaklı kelime; matchType verilmezse WORD. */
public record FilterTermRequest(String term, MatchType matchType) {
}
