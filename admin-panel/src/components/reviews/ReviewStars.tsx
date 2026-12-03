/** Yıldızla puan gösterimi; ekran okuyucu "5 üzerinden 4 puan" duyurur. */
export default function ReviewStars({ rating }: { rating: number }) {
    const value = Math.min(5, Math.max(0, Math.round(rating)));
    return (
        <span className="review-stars" role="img" aria-label={`5 üzerinden ${value} puan`}>
            {"★".repeat(value)}<span className="review-stars-off">{"★".repeat(5 - value)}</span>
        </span>
    );
}
