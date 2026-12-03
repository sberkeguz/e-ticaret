package com.sarikaya.e_ticaret.review.dto.admin;

/** Yorumu yazan gerçek kullanıcı; yalnızca admin ekranına döner, mağaza yanıtlarında yer almaz. */
public record AdminReviewUser(long id, String username, String firstName, String lastName, String email) {
}
