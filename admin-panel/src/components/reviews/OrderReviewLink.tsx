import { Link } from "react-router-dom";
import { STATUS_BADGES, STATUS_LABELS, useMyReviewFor } from "../../reviews";
import "../../reviews.css";

/**
 * Siparişlerim'de teslim edilen ürün satırındaki bağlantı: yorum yoksa "Değerlendir", varsa
 * "Değerlendirmeni gör / düzenle" ve yorumun durumu. İkisi de ürün sayfasının #reviews bölümüne gider.
 * Kullanıcının yorumları (GET /api/reviews/mine) bütün satırlar için tek istekle okunur; okunamazsa
 * "Değerlendir" gösterilir (ürün sayfası doğru durumu zaten gösterir).
 */
export default function OrderReviewLink({ productId }: { productId: number }) {
    const state = useMyReviewFor(productId);
    if (state.status === "loading") return null;
    const review = state.status === "ready" ? state.data : null;
    const to = `/product/${productId}#reviews`;
    return (
        <span className="order-review">
            <Link className="button button-quiet button-small" to={to}>{review ? "Değerlendirmeni gör / düzenle" : "Değerlendir"}</Link>
            {review && <span className={`badge ${STATUS_BADGES[review.status]}`}>{STATUS_LABELS[review.status]}</span>}
        </span>
    );
}
