package com.sarikaya.e_ticaret.review.dto.admin;

import com.sarikaya.e_ticaret.review.entity.RejectReason;

/** Reddetme gövdesi; expectedUpdatedAt (listede görülen updatedAt) ve sebep zorunlu (LINK, CONTACT, INAPPROPRIATE, FORMAT). */
public record RejectRequest(RejectReason reason, java.time.Instant expectedUpdatedAt) {
}
