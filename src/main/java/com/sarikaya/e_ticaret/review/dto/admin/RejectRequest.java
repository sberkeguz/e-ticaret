package com.sarikaya.e_ticaret.review.dto.admin;

import com.sarikaya.e_ticaret.review.entity.RejectReason;

import java.util.List;

/**
 * Reddetme gövdesi; expectedUpdatedAt (listede görülen updatedAt) zorunlu. Sebepler (LINK, CONTACT, INAPPROPRIATE,
 * FORMAT) reasons listesinde birden fazla verilebilir (sahip isteği 2026-12-09); eski istemciler için tek reason da
 * kabul edilir. İkisi birleştirilir, en az bir sebep gerekir.
 */
public record RejectRequest(RejectReason reason, List<RejectReason> reasons, java.time.Instant expectedUpdatedAt) {
}
