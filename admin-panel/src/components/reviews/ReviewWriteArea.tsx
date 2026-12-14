import { useState } from "react";
import { Link } from "react-router-dom";
import type { OwnReview } from "../../types/reviews";
import { TEXTS, deleteReview, invalidateMyReviews, reviewLoginPath, type MyReviewHandle } from "../../reviews";
import ConfirmDialog from "../ConfirmDialog";
import OwnReviewCard from "./OwnReviewCard";
import ReviewForm from "./ReviewForm";

interface ReviewWriteAreaProps {
    productId: number;
    loggedIn: boolean;
    admin: boolean;
    me: MyReviewHandle;
    /** Kullanıcının yorumu değişti: özet ve liste yenilensin. */
    onChanged: () => void;
}

/** İlk bakışta gösterilen kendi yorum kartı sayısı; fazlası düğmeyle açılır. */
const OWN_VISIBLE = 3;

/**
 * Bölümün kullanıcıya özel kısmı. Misafire giriş bağlantısı, yöneticiye hiçbir şey (yönetici yorum yazamaz),
 * hakkı olmayana sebebini anlatan mesaj, hakkı olana form; altında her yorumu için "Sizin değerlendirmeniz" kartı
 * (düzenle/sil ile) gösterilir. Düzenlerken yeni yorum formu yerine düzenleme formu açılır. Yönetici gizlediyse düzenle düğmesi yoktur; silme her durumda açıktır.
 */
export default function ReviewWriteArea({ productId, loggedIn, admin, me, onChanged }: ReviewWriteAreaProps) {
    const [savedCount, setSavedCount] = useState(0);
    const [editingId, setEditingId] = useState<number | null>(null);
    const [notice, setNotice] = useState("");
    const [deletingReview, setDeletingReview] = useState<OwnReview | null>(null);
    const [deleting, setDeleting] = useState(false);
    const [deleteError, setDeleteError] = useState("");
    const [showAll, setShowAll] = useState(false);

    if (!loggedIn) {
        return <p className="review-login"><Link className="button button-quiet" to={reviewLoginPath(productId)}>{TEXTS.loginToReview}</Link></p>;
    }
    if (admin || me.state.status === "loading") return null;
    if (me.state.status === "error") {
        return (
            <p className="review-notice">
                Değerlendirme durumunuz şu anda yüklenemedi.{" "}
                <button className="button button-quiet" type="button" onClick={me.retry}>Tekrar dene</button>
            </p>
        );
    }

    const data = me.state.data;
    const { eligibility, nameOptions, reviews } = data;
    const editing = reviews.find((review) => review.id === editingId) ?? null;

    const saved = (updated: OwnReview) => {
        // SINIRSIZ YORUM (2026-12-11): kayıttan sonra form boş olarak açık kalır, yeni yorum yazılabilir.
        const others = reviews.filter((review) => review.id !== updated.id);
        me.set({ ...data, reviews: [updated, ...others].sort((a, b) => b.id - a.id) });
        setSavedCount((count) => count + 1);
        setEditingId(null);
        setNotice(updated.status === "PUBLISHED" ? TEXTS.published : "");
        invalidateMyReviews();
        onChanged();
    };

    const remove = async () => {
        if (!deletingReview || deleting) return;
        setDeleting(true);
        setDeleteError("");
        const result = await deleteReview(deletingReview.id);
        setDeleting(false);
        if (!result.ok) { setDeleteError(result.message); return; }
        me.set({ ...data, reviews: reviews.filter((review) => review.id !== deletingReview.id) });
        setDeletingReview(null);
        setNotice(TEXTS.deleted);
        invalidateMyReviews();
        onChanged();
    };

    const visible = showAll ? reviews : reviews.slice(0, OWN_VISIBLE);
    return (
        <>
            {notice && <p className="success-banner" role="status">{notice}</p>}
            {editing ? (
                <ReviewForm key={editing.id} productId={productId} nameOptions={nameOptions} existing={editing} focusOnOpen onSaved={saved} onCancel={() => setEditingId(null)} />
            ) : eligibility === "NOT_PURCHASED" ? (
                <p className="review-notice">{TEXTS.notPurchased}</p>
            ) : eligibility === "NOT_DELIVERED" ? (
                <p className="review-notice">{TEXTS.notDelivered}</p>
            ) : eligibility === "CAN_REVIEW" ? (
                <ReviewForm key={`new-${savedCount}`} productId={productId} nameOptions={nameOptions} onSaved={saved} />
            ) : null}
            {visible.filter((review) => review !== editing).map((review) => (
                <OwnReviewCard
                    key={review.id}
                    review={review}
                    actions={(
                        <div className="review-actions">
                            {review.status !== "HIDDEN" && (
                                <button className="button button-quiet" type="button" onClick={() => { setNotice(""); setEditingId(review.id); }}>Düzenle</button>
                            )}
                            <button className="button button-danger" type="button" onClick={() => { setDeleteError(""); setDeletingReview(review); }}>Sil</button>
                        </div>
                    )}
                />
            ))}
            {reviews.length > visible.length && (
                <button className="button button-quiet" type="button" onClick={() => setShowAll(true)}>
                    Diğer {reviews.length - visible.length} değerlendirmenizi göster
                </button>
            )}
            {deletingReview && (
                <ConfirmDialog
                    title="Değerlendirmeyi sil"
                    confirmLabel="Sil"
                    busyLabel="Siliniyor…"
                    busy={deleting}
                    onConfirm={() => { void remove(); }}
                    onCancel={() => setDeletingReview(null)}
                >
                    <p>{TEXTS.deleteConfirm}</p>
                    {deleteError && <p className="error-banner" role="alert">{deleteError}</p>}
                </ConfirmDialog>
            )}
        </>
    );
}
