import { useId, type ReactNode } from "react";
import type { OwnReview } from "../../types/reviews";
import { STATUS_BADGES, STATUS_LABELS, TEXTS, formatReviewDate, rejectReasonLabel } from "../../reviews";
import HelpfulButton from "./HelpfulButton";
import ReviewStars from "./ReviewStars";

/** Durumun kullanıcıya açıklaması (yayındaysa yok). */
function statusNote(review: OwnReview): string | null {
    if (review.status === "IN_REVIEW") return TEXTS.inReview;
    if (review.status === "HIDDEN") return TEXTS.hiddenByAdmin;
    if (review.status === "REJECTED") {
        const codes = review.statusReasons && review.statusReasons.length > 0 ? review.statusReasons : [review.statusReason];
        const reason = codes.map(rejectReasonLabel).filter((label): label is string => label !== null).join(", ");
        return `Değerlendirmeniz yayımlanmadı${reason ? ` (${reason})` : ""}. Düzenleyip tekrar gönderebilirsiniz.`;
    }
    return null;
}

/**
 * "Sizin değerlendirmeniz": kullanıcının kendi yorumu, durumu ne olursa olsun bölümün en üstünde.
 * Durum rozeti ve açıklaması görünür; düzenle/sil düğmeleri `actions` ile verilir.
 */
export default function OwnReviewCard({ review, actions }: { review: OwnReview; actions?: ReactNode }) {
    const titleId = useId();
    const note = statusNote(review);
    return (
        <section className="review-own" aria-labelledby={titleId}>
            <div className="review-card-head">
                <h3 id={titleId} className="review-own-title">Sizin değerlendirmeniz</h3>
                <span className={`badge ${STATUS_BADGES[review.status]}`}>{STATUS_LABELS[review.status]}</span>
            </div>
            {note && <p className="review-own-note">{note}</p>}
            <div className="review-card">
                <div className="review-card-head">
                    <span className="review-name">{review.displayName}</span>
                    {review.verifiedPurchase && <span className="badge badge-green">Satın aldı</span>}
                </div>
                <div className="review-meta">
                    <ReviewStars rating={review.rating} />
                    <time dateTime={review.createdAt}>{formatReviewDate(review.createdAt)}</time>
                    {review.edited && <span className="review-edited">Düzenlendi</span>}
                </div>
                {review.text && <p className="review-text">{review.text}</p>}
                {review.status === "PUBLISHED" && (
                    <HelpfulButton reviewId={review.id} helpfulCount={review.helpfulCount} votedByMe={false} mine />
                )}
            </div>
            {actions}
        </section>
    );
}
