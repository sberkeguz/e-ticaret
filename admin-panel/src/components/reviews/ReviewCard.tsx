import type { StoreReview } from "../../types/reviews";
import { formatReviewDate } from "../../reviews";
import HelpfulButton from "./HelpfulButton";
import ReviewStars from "./ReviewStars";

/** Mağazadaki bir yorum: isim, yıldız, tarih, "Satın aldı" rozeti, metin (düz yazı), faydalı düğmesi. */
export default function ReviewCard({ review }: { review: StoreReview }) {
    return (
        <article className="review-card">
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
            <HelpfulButton reviewId={review.id} helpfulCount={review.helpfulCount} votedByMe={review.votedByMe} mine={review.mine} />
        </article>
    );
}
