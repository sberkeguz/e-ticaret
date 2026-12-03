package com.sarikaya.e_ticaret.review.dto;

import java.util.List;

/** Yorum listesi sayfası; nextCursor null ise son sayfadır. */
public record ReviewPage(List<StoreReview> items, String nextCursor) {
}
