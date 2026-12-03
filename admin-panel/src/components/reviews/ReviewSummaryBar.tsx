import type { ReviewSummary } from "../../types/reviews";
import { summaryText } from "../../reviews";

interface ReviewSummaryBarProps {
    summary: ReviewSummary;
    /** Seçili yıldız süzgeci (yoksa null). */
    star: number | null;
    /** Çubuğa tıklanınca: aynı yıldız yeniden seçilirse süzgeç kalkar (null). */
    onStar: (star: number | null) => void;
}

/** Özet satırı ve 5'ten 1'e yıldız dağılımı. Her çubuk listeyi o yıldıza süzen bir düğmedir. */
export default function ReviewSummaryBar({ summary, star, onStar }: ReviewSummaryBarProps) {
    const total = summary.ratingCount || 0;
    return (
        <div className="review-summary">
            <p className="review-summary-line">{summaryText(summary)}</p>
            {total > 0 && (
                <ul className="review-bars" aria-label="Yıldız dağılımı">
                    {[5, 4, 3, 2, 1].map((value) => {
                        const count = summary.distribution[String(value) as keyof ReviewSummary["distribution"]] ?? 0;
                        return (
                            <li key={value}>
                                <button
                                    type="button"
                                    className={`review-bar-button${star === value ? " active" : ""}`}
                                    aria-pressed={star === value}
                                    aria-label={`${value} yıldız, ${count} değerlendirme`}
                                    onClick={() => onStar(star === value ? null : value)}
                                >
                                    <span className="review-bar-label">{value} ★</span>
                                    <span className="review-bar-track" aria-hidden="true">
                                        <span className="review-bar-fill" style={{ width: `${Math.round((count / total) * 100)}%` }} />
                                    </span>
                                    <span className="review-bar-count">{count}</span>
                                </button>
                            </li>
                        );
                    })}
                </ul>
            )}
        </div>
    );
}
