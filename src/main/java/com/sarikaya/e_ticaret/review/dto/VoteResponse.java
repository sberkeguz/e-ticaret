package com.sarikaya.e_ticaret.review.dto;

/** PUT/DELETE /api/reviews/{id}/vote yanıtı. */
public record VoteResponse(int helpfulCount, boolean votedByMe) {
}
