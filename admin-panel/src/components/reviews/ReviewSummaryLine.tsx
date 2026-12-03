import { summaryText, useReviewSummary } from "../../reviews";
import "../../reviews.css";

/**
 * Ürün başlığının altındaki puan satırı ("4,8 ★ · 166 Değerlendirme · 52 Yorum"). Tıklanınca
 * değerlendirmeler bölümüne kayar. Özet yüklenemezse hiçbir şey göstermez (hata mesajı bölümdedir).
 */
export default function ReviewSummaryLine({ productId }: { productId: number }) {
    const summary = useReviewSummary(productId);
    if (summary.status !== "ready") return <div className="review-line review-line-empty" aria-hidden="true" />;
    return (
        <a
            className="review-line"
            href="#reviews"
            onClick={(event) => {
                event.preventDefault();
                document.getElementById("reviews")?.scrollIntoView({ behavior: "smooth", block: "start" });
            }}
        >
            {summaryText(summary.data)}
        </a>
    );
}
