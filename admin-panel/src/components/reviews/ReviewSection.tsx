import { useEffect, useId, useState } from "react";
import { useSearchParams } from "react-router-dom";
import { REVIEW_SORTS, TEXTS, parseSort, parseStar, parseTopic, reloadSummary, useLoggedIn, useMyReviewState, useReviewSummary, useRole } from "../../reviews";
import AiSummaryBox from "./AiSummaryBox";
import ReviewList from "./ReviewList";
import ReviewSummaryBar from "./ReviewSummaryBar";
import ReviewTopicChips from "./ReviewTopicChips";
import ReviewWriteArea from "./ReviewWriteArea";
import "../../reviews.css";

/**
 * Ürün sayfasının "Değerlendirmeler" bölümü (#reviews): özet ve dağılım, varsa yapay zekâ "Değerlendirme Özeti"
 * kutusu, kullanıcının kendi yorumu ya da
 * formu, sıralanıp süzülebilen liste. Sıralama ve yıldız süzgeci URL'de (?sort=&star=) durur; böylece
 * yenilemede ve geri tuşunda korunur. Yüklenemezse tek bir hata mesajı ve "Tekrar dene" görünür;
 * sayfanın geri kalanı etkilenmez.
 * "Benzer ürünler" ile başka ürüne geçilince sayfa bileşeni yeniden kurulmaz; bu yüzden bölüm ürün id'siyle
 * anahtarlanır ve önceki ürünün bildirimi, hata durumu, düzenleme formu gibi hiçbir durumu yeni ürüne taşınmaz.
 */
export default function ReviewSection({ productId }: { productId: number }) {
    return <ProductReviews key={productId} productId={productId} />;
}

function ProductReviews({ productId }: { productId: number }) {
    const titleId = useId();
    const [params, setParams] = useSearchParams();
    const sort = parseSort(params.get("sort"));
    const star = parseStar(params.get("star"));
    const topic = parseTopic(params.get("topic"));
    const summary = useReviewSummary(productId);
    const loggedIn = useLoggedIn();
    const admin = useRole() === "ADMIN";
    const me = useMyReviewState(productId, loggedIn && !admin);
    const [listVersion, setListVersion] = useState(0);
    const [listFailed, setListFailed] = useState(false);

    // Siparişlerim'den "#reviews" ile gelindiyse içerik yüklenince bölüme kaydırılır.
    useEffect(() => {
        if (window.location.hash === "#reviews") document.getElementById("reviews")?.scrollIntoView({ block: "start" });
    }, []);

    const setParam = (name: string, value: string | null) => {
        setParams((current) => {
            const next = new URLSearchParams(current);
            if (value === null) next.delete(name); else next.set(name, value);
            return next;
        }, { replace: true });
    };

    /** Kendi yorumu değişti (yazıldı, düzenlendi, silindi): sayılar ve liste sunucudan yeniden okunur. */
    const refresh = () => {
        void reloadSummary(productId, true);
        setListVersion((current) => current + 1);
    };

    const retry = () => {
        setListFailed(false);
        refresh();
        if (me.state.status === "error") me.retry();
    };

    const ownReview = loggedIn && me.state.status === "ready" ? me.state.data.review : null;
    const failed = summary.status === "error" || listFailed;

    return (
        <section className="surface reviews" id="reviews" aria-labelledby={titleId}>
            <h2 id={titleId} className="section-title">Değerlendirmeler</h2>

            {failed ? (
                <div className="review-error" role="alert">
                    <span>{TEXTS.loadFailed}</span>{" "}
                    <button className="button button-quiet" type="button" onClick={retry}>Tekrar dene</button>
                </div>
            ) : summary.status === "loading" ? (
                <p className="section-caption" role="status">Değerlendirmeler yükleniyor…</p>
            ) : (
                <>
                    <ReviewSummaryBar summary={summary.data} star={star} onStar={(value) => setParam("star", value ? String(value) : null)} />
                    <AiSummaryBox summary={summary.data} />
                </>
            )}

            <ReviewWriteArea productId={productId} loggedIn={loggedIn} admin={admin} me={me} onChanged={refresh} />

            {!failed && (
                <>
                    <ReviewTopicChips key={listVersion} productId={productId} topic={topic} onTopic={(value) => setParam("topic", value ? String(value) : null)} />
                    <div className="review-toolbar">
                        <label className="review-sort">
                            <span>Sırala</span>
                            <select className="select" value={sort} onChange={(event) => setParam("sort", event.target.value === "newest" ? null : event.target.value)}>
                                {REVIEW_SORTS.map((option) => <option key={option.value} value={option.value}>{option.label}</option>)}
                            </select>
                        </label>
                    </div>
                    <ReviewList
                        key={`${listVersion}-${sort}-${star}-${topic}`}
                        productId={productId}
                        sort={sort}
                        star={star}
                        topic={topic}
                        hideMine={Boolean(ownReview)}
                        ratingCount={summary.status === "ready" ? summary.data.ratingCount : null}
                        onLoadError={() => setListFailed(true)}
                    />
                </>
            )}
        </section>
    );
}
