package com.sarikaya.e_ticaret.review.dto.admin;

/** Gizleme gövdesi; not zorunlu, en çok 500 karakter, yalnızca admin ekranında görünür. */
public record HideRequest(String note) {
}
