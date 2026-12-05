import { useEffect, useRef, useState } from "react";
import type { ReviewSort, StoreReview } from "../../types/reviews";
import { fetchReviews } from "../../reviews";
import ReviewCard from "./ReviewCard";

interface ReviewListProps {
    productId: number;
    sort: ReviewSort;
    star: number | null;
    /** Konu süzgeci (konu id'si) ya da null. */
    topic: number | null;
    /** Kullanıcının kendi yorumu bölümün üstünde ayrıca gösteriliyorsa listede tekrar edilmez. */
    hideMine: boolean;
    /** Ürünün toplam puan sayısı (bilinmiyorsa null): hiç puan yoksa ayrıca "yorum yok" yazılmaz. */
    ratingCount: number | null;
    /** İlk sayfa yüklenemedi: hata mesajını bölüm gösterir. */
    onLoadError: () => void;
}

/**
 * Metinli yorumların listesi: sayfa başına 10 yorum, "Daha fazla göster" ile sunucunun imleciyle devam eder.
 * Aynı yorum iki kez gelirse (ör. sayfalar arasında sıra değişti) id ile tekilleştirilir.
 * Sıralama ya da süzgeç değişince bileşen yeniden kurulur (bkz. ReviewSection'daki key).
 */
export default function ReviewList({ productId, sort, star, topic, hideMine, ratingCount, onLoadError }: ReviewListProps) {
    const [items, setItems] = useState<StoreReview[]>([]);
    const [cursor, setCursor] = useState<string | null>(null);
    const [loading, setLoading] = useState(true);
    const [loaded, setLoaded] = useState(false);
    const [moreError, setMoreError] = useState("");
    const onLoadErrorRef = useRef(onLoadError);
    useEffect(() => { onLoadErrorRef.current = onLoadError; });

    useEffect(() => {
        let active = true;
        void fetchReviews(productId, sort, star, null, topic).then((result) => {
            if (!active) return;
            setLoading(false);
            if (!result.ok) { onLoadErrorRef.current(); return; }
            setItems(result.data.items);
            setCursor(result.data.nextCursor);
            setLoaded(true);
        });
        return () => { active = false; };
    }, [productId, sort, star, topic]);

    const loadMore = async () => {
        if (!cursor || loading) return;
        setLoading(true);
        setMoreError("");
        const result = await fetchReviews(productId, sort, star, cursor, topic);
        setLoading(false);
        if (!result.ok) { setMoreError(result.message); return; }
        setItems((current) => {
            const seen = new Set(current.map((item) => item.id));
            return [...current, ...result.data.items.filter((item) => !seen.has(item.id))];
        });
        setCursor(result.data.nextCursor);
    };

    if (!loaded) return loading ? <p className="section-caption" role="status">Değerlendirmeler yükleniyor…</p> : null;

    const visible = hideMine ? items.filter((item) => !item.mine) : items;
    if (visible.length === 0 && !cursor) {
        if (!star && !topic && ratingCount === 0) return null;
        const text = topic ? "Bu konuda yazılmış yorum yok." : star ? "Bu puanla yazılmış yorum yok." : "Henüz yazılı yorum yok.";
        return <p className="section-caption review-empty">{text}</p>;
    }

    return (
        <>
            <ul className="review-list" aria-label="Yorumlar">
                {visible.map((review) => <li key={review.id}><ReviewCard review={review} /></li>)}
            </ul>
            {moreError && <p className="error-banner" role="alert">{moreError}</p>}
            {cursor && (
                <button className="button button-quiet review-more" type="button" disabled={loading} onClick={() => { void loadMore(); }}>
                    {loading ? "Yükleniyor…" : "Daha fazla göster"}
                </button>
            )}
        </>
    );
}
