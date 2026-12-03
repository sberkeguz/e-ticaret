package com.sarikaya.e_ticaret.review.dto.admin;

import java.time.Instant;

/** Yayımlama gövdesi; expectedUpdatedAt (admin'in listede gördüğü sürümün updatedAt değeri) zorunlu. */
public record PublishRequest(Instant expectedUpdatedAt) {
}
