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

/**
 * Bölümün kullanıcıya özel kısmı. Misafire giriş bağlantısı, yöneticiye hiçbir şey (yönetici yorum yazamaz),
 * hakkı olmayana sebebini anlatan mesaj, hakkı olana form, yorumu olana "Sizin değerlendirmeniz" kartı
 * (düzenle/sil ile) gösterilir. Yönetici gizlediyse düzenle düğmesi yoktur; silme her durumda açıktır.
 */
export default function ReviewWriteArea({ productId, loggedIn, admin, me, onChanged }: ReviewWriteAreaProps) {
    const [savedCount, setSavedCount] = useState(0);
    const [editing, setEditing] = useState(false);
    const [notice, setNotice] = useState("");
    const [confirmDelete, setConfirmDelete] = useState(false);
    const [deleting, setDeleting] = useState(false);
    const [deleteError, setDeleteError] = useState("");
    /** Sunucunun silmeyi onayladığı yorum: /me yeniden okunurken kartı (ve "Sil" düğmesi) gösterilmez. */
    const [removedId, setRemovedId] = useState<number | null>(null);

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
    const { eligibility, nameOptions } = data;
    const review = data.review && data.review.id !== removedId ? data.review : null;
    const awaitingAfterDelete = Boolean(data.review) && data.review?.id === removedId;

    const saved = (updated: OwnReview) => {
        // SINIRSIZ YORUM (2026-12-11): kayıttan sonra form boş olarak açık kalır, yeni yorum yazılabilir.
        // Geri almak için: me.set({ ...data, eligibility: "ALREADY_REVIEWED", review: updated });
        me.set({ ...data, eligibility: "CAN_REVIEW", review: null });
        setSavedCount((count) => count + 1);
        setEditing(false);
        setNotice(updated.status === "PUBLISHED" ? TEXTS.published : "");
        invalidateMyReviews();
        onChanged();
    };

    const remove = async () => {
        if (!review || deleting) return;
        setDeleting(true);
        setDeleteError("");
        const result = await deleteReview(review.id);
        setDeleting(false);
        if (!result.ok) { setDeleteError(result.message); return; }
        setConfirmDelete(false);
        setEditing(false);
        setRemovedId(review.id);
        setNotice(TEXTS.deleted);
        invalidateMyReviews();
        me.reload();
        onChanged();
    };

    const banner = notice && <p className="success-banner" role="status">{notice}</p>;

    if (review && editing) {
        return (
            <ReviewForm productId={productId} nameOptions={nameOptions} existing={review} focusOnOpen onSaved={saved} onCancel={() => setEditing(false)} />
        );
    }

    if (review) {
        return (
            <>
                {banner}
                <OwnReviewCard
                    review={review}
                    actions={(
                        <div className="review-actions">
                            {review.status !== "HIDDEN" && (
                                <button className="button button-quiet" type="button" onClick={() => { setNotice(""); setEditing(true); }}>Düzenle</button>
                            )}
                            <button className="button button-danger" type="button" onClick={() => { setDeleteError(""); setConfirmDelete(true); }}>Sil</button>
                        </div>
                    )}
                />
                {confirmDelete && (
                    <ConfirmDialog
                        title="Değerlendirmeyi sil"
                        confirmLabel="Sil"
                        busyLabel="Siliniyor…"
                        busy={deleting}
                        onConfirm={() => { void remove(); }}
                        onCancel={() => setConfirmDelete(false)}
                    >
                        <p>{TEXTS.deleteConfirm}</p>
                        {deleteError && <p className="error-banner" role="alert">{deleteError}</p>}
                    </ConfirmDialog>
                )}
            </>
        );
    }

    // Silme onaylandı, yeni yazma hakkı sunucudan okunuyor: yalnızca "silindi" bildirimi görünür.
    if (awaitingAfterDelete) return banner || null;
    if (eligibility === "NOT_PURCHASED") return <>{banner}<p className="review-notice">{TEXTS.notPurchased}</p></>;
    if (eligibility === "NOT_DELIVERED") return <>{banner}<p className="review-notice">{TEXTS.notDelivered}</p></>;
    if (eligibility === "CAN_REVIEW") {
        return <>{banner}<ReviewForm key={`${notice}-${savedCount}`} productId={productId} nameOptions={nameOptions} onSaved={saved} /></>;
    }
    return banner || null;
}
