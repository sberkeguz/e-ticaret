package com.sarikaya.e_ticaret.review.dto.admin;

import java.util.List;

/** Admin yorum listesinin sayfası; page 0'dan başlar (AdminOrderPageResponse ile aynı biçim). */
public record AdminReviewPage(List<AdminReviewItem> items, int page, int size, long totalItems, int totalPages) {
}
