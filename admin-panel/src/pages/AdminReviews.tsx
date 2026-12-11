import { useEffect, useId, useRef, useState } from "react";
import { Link, useSearchParams } from "react-router-dom";
import ConfirmDialog from "../components/ConfirmDialog";
import ReviewStars from "../components/reviews/ReviewStars";
import {
    MATCH_TYPE_LABELS, type AdminReviewQuery, addFilterTerm, deleteFilterTerm, setFilterTermSevere, fetchAdminReviews, fetchFilterTerms, filterReasonLabel, hideReview,
    notifyPendingChanged, publishReview, rejectReview, restoreReview,
} from "../adminReviews";
import { CONFLICT_MESSAGE, REJECT_REASON_LABELS, STATUS_BADGES, STATUS_LABELS, formatReviewDate, parseStar, request, type ApiResult, type Loadable } from "../reviews";
import type { ProductResponse } from "../types/api";
import type { AdminReview, AdminReviewPage, FilterMatchType, RejectReason, ReviewFilterTerm, ReviewStatus } from "../types/reviews";
import "../reviews.css";
import { MismatchQueue, TopicManager } from "./AdminReviewAi";

type Tab = "reviews" | "terms" | "mismatch" | "topics";

const STATUS_FILTERS: ReviewStatus[] = ["PUBLISHED", "IN_REVIEW", "REJECTED", "HIDDEN", "DELETED"];
const REJECT_REASONS = Object.keys(REJECT_REASON_LABELS) as RejectReason[];
const DATE = /^\d{4}-\d{2}-\d{2}$/;

/**
 * URL'deki süzgeçlerden yalnızca tanınan değerler alınır; tanınmayan durum, puan, ürün ya da tarih yok
 * sayılır (seçim kutusu "Tümü" gösterir, istek de o değeri göndermez).
 */
function readQuery(params: URLSearchParams): AdminReviewQuery {
    const status = params.get("status") ?? "";
    const productId = params.get("productId") ?? "";
    const from = params.get("from") ?? "";
    const to = params.get("to") ?? "";
    return {
        status: STATUS_FILTERS.includes(status as ReviewStatus) ? status : "",
        productId: /^\d+$/.test(productId) ? productId : "",
        rating: String(parseStar(params.get("rating")) ?? ""),
        from: DATE.test(from) ? from : "",
        to: DATE.test(to) ? to : "",
        page: Math.max(0, Math.floor(Number(params.get("page"))) || 0),
    };
}

/**
 * /admin/reviews: yorum moderasyonu ve yasaklı kelime listesi. Süzgeçler, sayfa ve sekme URL'de durur.
 * Yönetici gerçek kullanıcıyı (kullanıcı adı, ad soyad, e-posta) görür; bu bilgi yalnızca yönetici
 * API'sinden gelir. Bütün metinler düz yazı olarak basılır.
 */
export default function AdminReviews() {
    const [params, setParams] = useSearchParams();
    const rawTab = params.get("tab");
    const tab: Tab = rawTab === "terms" || rawTab === "mismatch" || rawTab === "topics" ? rawTab : "reviews";
    const selectTab = (next: Tab) => setParams(next === "reviews" ? {} : { tab: next }, { replace: true });
    const tabButton = (value: Tab, label: string) => (
        <button type="button" role="tab" aria-selected={tab === value} className={`button ${tab === value ? "button-primary" : "button-quiet"}`} onClick={() => selectTab(value)}>{label}</button>
    );

    return (
        <>
            <div className="page-heading">
                <div>
                    <div className="eyebrow">YÖNETİM</div>
                    <h1 className="page-title">Yorumlar</h1>
                    <p className="page-subtitle">Ürün yorumlarını inceleyin, yayımlayın ya da gizleyin.</p>
                </div>
            </div>
            <div className="admin-reviews-tabs" role="tablist" aria-label="Yorum yönetimi">
                {tabButton("reviews", "Yorumlar")}
                {tabButton("terms", "Yasaklı kelimeler")}
                {tabButton("mismatch", "Çelişki kuyruğu")}
                {tabButton("topics", "Konular")}
            </div>
            {tab === "reviews" && <ReviewModeration />}
            {tab === "terms" && <FilterTerms />}
            {tab === "mismatch" && <MismatchQueue />}
            {tab === "topics" && <TopicManager />}
        </>
    );
}

type Dialog = { kind: "hide"; review: AdminReview } | { kind: "reject"; review: AdminReview } | null;

function ReviewModeration() {
    const [params, setParams] = useSearchParams();
    const query = readQuery(params);
    const queryKey = JSON.stringify(query);
    const [list, setList] = useState<Loadable<AdminReviewPage>>({ status: "loading" });
    const [version, setVersion] = useState(0);
    const [products, setProducts] = useState<ProductResponse[]>([]);
    const [error, setError] = useState("");
    const [busyId, setBusyId] = useState<number | null>(null);
    const [dialog, setDialog] = useState<Dialog>(null);
    const [note, setNote] = useState("");
    const [reasons, setReasons] = useState<RejectReason[]>([]);
    const [dialogError, setDialogError] = useState("");
    /** Çift tıklamada ikinci istek gitmesin diye (durum güncellemesi bir sonraki çizimde görünür). */
    const busyRef = useRef(false);

    useEffect(() => {
        let active = true;
        void request<ProductResponse[]>("/api/products").then((result) => {
            if (active && result.ok && Array.isArray(result.data)) setProducts(result.data);
        });
        return () => { active = false; };
    }, []);

    // URL'de tanınmayan süzgeç değeri varsa adres temizlenir (istek zaten yalnızca tanınanlarla gider).
    useEffect(() => {
        const clean = JSON.parse(queryKey) as AdminReviewQuery;
        const stale = (["status", "productId", "rating", "from", "to"] as const)
            .filter((name) => params.has(name) && params.get(name) !== clean[name]);
        if (stale.length === 0) return;
        setParams((current) => {
            const next = new URLSearchParams(current);
            stale.forEach((name) => next.delete(name));
            return next;
        }, { replace: true });
    }, [params, queryKey, setParams]);

    useEffect(() => {
        let active = true;
        const current = JSON.parse(queryKey) as AdminReviewQuery;
        void fetchAdminReviews(current).then((result) => {
            if (!active) return;
            // İşlemden sonra sayfa sayısı azaldıysa (ör. son sayfadaki tek yorum yayımlandı) geçerli son sayfaya dönülür.
            if (result.ok && current.page > 0 && current.page >= result.data.totalPages) {
                const last = Math.max(0, result.data.totalPages - 1);
                setParams((existing) => {
                    const next = new URLSearchParams(existing);
                    if (last > 0) next.set("page", String(last)); else next.delete("page");
                    return next;
                }, { replace: true });
                return;
            }
            setList(result.ok ? { status: "ready", data: result.data } : { status: "error" });
        });
        return () => { active = false; };
    }, [queryKey, version, setParams]);

    const setFilter = (name: string, value: string) => {
        setParams((current) => {
            const next = new URLSearchParams(current);
            if (value) next.set(name, value); else next.delete(name);
            if (name !== "page") next.delete("page");
            return next;
        }, { replace: true });
    };

    /**
     * İşlemi yapar; başarılı ya da 409 (durum değişmiş) ise liste ve rozet yenilenir. Hata sayfanın üstünde
     * görünür; `inDialog` true ise 409 dışındaki hatalar çağırana bırakılır (pencerede gösterilir).
     * Başka bir işlem sürerken çağrılırsa istek atılmaz ve null döner (çift tıklama).
     */
    const run = async (review: AdminReview, action: () => Promise<ApiResult<unknown>>, inDialog = false): Promise<ApiResult<unknown> | null> => {
        if (busyRef.current) return null;
        busyRef.current = true;
        setBusyId(review.id);
        setError("");
        const result = await action();
        busyRef.current = false;
        setBusyId(null);
        if (result.ok || result.status === 409) {
            setVersion((current) => current + 1);
            notifyPendingChanged();
        }
        if (!result.ok && (result.status === 409 || !inDialog)) setError(result.status === 409 ? CONFLICT_MESSAGE : result.message);
        return result;
    };

    const openDialog = (next: Dialog) => {
        setNote("");
        setReasons([]);
        setDialogError("");
        setDialog(next);
    };

    const confirmDialog = async () => {
        if (!dialog) return;
        if (dialog.kind === "hide" && !note.trim()) { setDialogError("Lütfen gizleme sebebini yazın."); return; }
        if (dialog.kind === "reject" && reasons.length === 0) { setDialogError("Lütfen bir ret sebebi seçin."); return; }
        const { review } = dialog;
        setDialogError("");
        const result = await run(review, () => (dialog.kind === "hide" ? hideReview(review.id, note.trim()) : rejectReview(review.id, REJECT_REASONS.filter((value) => reasons.includes(value)), review.updatedAt)), true);
        if (!result) return;
        if (result.ok || result.status === 409) { setDialog(null); return; }
        // Sunucu ya da ağ hatası: pencere açık kalır, yazılan not ve seçim korunur, hata pencerede görünür.
        setDialogError(result.message);
    };

    const data = list.status === "ready" ? list.data : null;

    return (
        <section className="surface surface-pad">
            <div className="admin-reviews-filters">
                <label className="field">
                    <span className="field-label">Durum</span>
                    <select className="select" value={query.status} onChange={(event) => setFilter("status", event.target.value)}>
                        <option value="">Tüm durumlar</option>
                        {STATUS_FILTERS.map((status) => <option key={status} value={status}>{STATUS_LABELS[status]}</option>)}
                    </select>
                </label>
                <label className="field">
                    <span className="field-label">Ürün</span>
                    <select className="select" value={query.productId} onChange={(event) => setFilter("productId", event.target.value)}>
                        <option value="">Tüm ürünler</option>
                        {products.map((item) => <option key={item.id} value={String(item.id)}>{item.name}</option>)}
                    </select>
                </label>
                <label className="field">
                    <span className="field-label">Puan</span>
                    <select className="select" value={query.rating} onChange={(event) => setFilter("rating", event.target.value)}>
                        <option value="">Tüm puanlar</option>
                        {[5, 4, 3, 2, 1].map((value) => <option key={value} value={String(value)}>{value} yıldız</option>)}
                    </select>
                </label>
                <label className="field">
                    <span className="field-label">Başlangıç</span>
                    <input className="input" type="date" value={query.from} onChange={(event) => setFilter("from", event.target.value)} />
                </label>
                <label className="field">
                    <span className="field-label">Bitiş</span>
                    <input className="input" type="date" value={query.to} onChange={(event) => setFilter("to", event.target.value)} />
                </label>
            </div>

            {error && <p className="error-banner" role="alert">{error}</p>}
            {list.status === "loading" && <p className="section-caption" role="status">Yorumlar yükleniyor…</p>}
            {list.status === "error" && (
                <p className="error-banner">
                    Yorumlar yüklenemedi.{" "}
                    <button className="button button-quiet button-small" type="button" onClick={() => setVersion((current) => current + 1)}>Tekrar dene</button>
                </p>
            )}
            {data && data.items.length === 0 && <p className="section-caption">Bu süzgeçlere uyan yorum yok.</p>}
            {data && data.items.length > 0 && (
                <div className="table-wrap">
                    <table className="data-table">
                        <thead>
                            <tr>
                                <th>Tarih</th><th>Ürün</th><th>Kullanıcı</th><th>Puan</th><th>Yorum</th><th>Durum</th><th>İşlemler</th>
                            </tr>
                        </thead>
                        <tbody>
                            {data.items.map((review) => (
                                <ReviewRow
                                    key={review.id}
                                    review={review}
                                    busy={busyId === review.id}
                                    onHide={() => openDialog({ kind: "hide", review })}
                                    onReject={() => openDialog({ kind: "reject", review })}
                                    onRestore={() => { void run(review, () => restoreReview(review.id)); }}
                                    onPublish={() => { void run(review, () => publishReview(review.id, review.updatedAt)); }}
                                />
                            ))}
                        </tbody>
                    </table>
                </div>
            )}
            {data && data.totalPages > 1 && (
                <div className="button-row" style={{ marginTop: 14 }}>
                    <button className="button button-quiet" type="button" disabled={query.page <= 0} onClick={() => setFilter("page", String(query.page - 1))}>Önceki</button>
                    <span className="section-caption">Sayfa {query.page + 1} / {data.totalPages}</span>
                    <button className="button button-quiet" type="button" disabled={query.page + 1 >= data.totalPages} onClick={() => setFilter("page", String(query.page + 1))}>Sonraki</button>
                </div>
            )}

            {dialog && (
                <ConfirmDialog
                    title={dialog.kind === "hide" ? "Yorumu gizle" : "Yorumu reddet"}
                    confirmLabel={dialog.kind === "hide" ? "Gizle" : "Reddet"}
                    busyLabel={dialog.kind === "hide" ? "Gizleniyor…" : "Reddediliyor…"}
                    busy={busyId === dialog.review.id}
                    onConfirm={() => { void confirmDialog(); }}
                    onCancel={() => setDialog(null)}
                >
                    {dialog.kind === "hide" ? (
                        <label className="field">
                            <span className="field-label">Gizleme notu</span>
                            <textarea className="textarea" maxLength={500} value={note} onChange={(event) => setNote(event.target.value)} />
                        </label>
                    ) : (
                        <fieldset className="review-name-options" style={{ border: 0, padding: 0, margin: 0 }}>
                            <legend className="field-label">Ret sebepleri (birden fazla seçilebilir)</legend>
                            {REJECT_REASONS.map((value) => (
                                <label key={value} className="review-name-option">
                                    <input type="checkbox" name="rejectReason" value={value} checked={reasons.includes(value)}
                                        onChange={(event) => setReasons((current) => event.target.checked
                                            ? [...current, value] : current.filter((item) => item !== value))} />
                                    <span>{REJECT_REASON_LABELS[value]}</span>
                                </label>
                            ))}
                        </fieldset>
                    )}
                    {dialogError && <p className="error-banner" role="alert" style={{ marginTop: 12 }}>{dialogError}</p>}
                </ConfirmDialog>
            )}
        </section>
    );
}

interface ReviewRowProps {
    review: AdminReview;
    busy: boolean;
    onHide: () => void;
    onRestore: () => void;
    onPublish: () => void;
    onReject: () => void;
}

function ReviewRow({ review, busy, onHide, onRestore, onPublish, onReject }: ReviewRowProps) {
    const { user } = review;
    const fullName = [user.firstName, user.lastName].filter(Boolean).join(" ");
    const rejectCodes = review.rejectReasons && review.rejectReasons.length > 0 ? review.rejectReasons : review.rejectReason ? [review.rejectReason] : [];
    const reject = rejectCodes.length > 0 ? rejectCodes.map((code) => REJECT_REASON_LABELS[code] ?? "diğer").join(", ") : null;
    return (
        <tr>
            <td>
                {formatReviewDate(review.createdAt)}
                {review.editedAt && <div className="section-caption">Düzenlendi</div>}
            </td>
            <td><Link to={`/product/${review.productId}`}>{review.productName}</Link></td>
            <td>
                <div className="admin-review-user">
                    <b>{user.username}</b>
                    {fullName && <span>{fullName}</span>}
                    {user.email && <span>{user.email}</span>}
                    <span className="section-caption">Görünen isim: {review.displayName}</span>
                </div>
            </td>
            <td><ReviewStars rating={review.rating} /></td>
            <td><div className="admin-review-text">{review.text ?? <span className="section-caption">Metinsiz</span>}</div></td>
            <td>
                <div className="admin-review-user">
                    <span><span className={`badge ${STATUS_BADGES[review.status]}`}>{STATUS_LABELS[review.status]}</span></span>
                    {review.filterReasons.length > 0 && <span>Filtre: {review.filterReasons.map(filterReasonLabel).join(", ")}</span>}
                    {reject && <span>Ret sebebi: {reject}</span>}
                    {review.hideNote && <span>Gizleme notu: {review.hideNote}</span>}
                    {/* SATIN ALMA ŞARTI KAPALI (2026-12-11): sipariş vermeyen de yorum yazabildiği için bu etiket yanıltıcı.
                        Geri açmak için alttaki satırı yorumdan çıkar (bkz. ReviewEligibility.evaluate).
                    {!review.purchaseValid && <span><span className="badge badge-red">Satın alma geçersiz (iptal/iade)</span></span>} */}
                </div>
            </td>
            <td>
                <div className="button-row">
                    {review.status === "PUBLISHED" && <button className="button button-danger button-small" type="button" disabled={busy} onClick={onHide}>Gizle</button>}
                    {review.status === "HIDDEN" && <button className="button button-quiet button-small" type="button" disabled={busy} onClick={onRestore}>Geri al</button>}
                    {review.status === "REJECTED" && <button className="button button-primary button-small" type="button" disabled={busy} onClick={onPublish}>Yayımla</button>}
                    {review.status === "IN_REVIEW" && (
                        <>
                            <button className="button button-primary button-small" type="button" disabled={busy} onClick={onPublish}>Yayımla</button>
                            <button className="button button-danger button-small" type="button" disabled={busy} onClick={onReject}>Reddet</button>
                        </>
                    )}
                </div>
            </td>
        </tr>
    );
}

function FilterTerms() {
    const termId = useId();
    const [terms, setTerms] = useState<Loadable<ReviewFilterTerm[]>>({ status: "loading" });
    const [version, setVersion] = useState(0);
    const [term, setTerm] = useState("");
    const [matchType, setMatchType] = useState<FilterMatchType>("WORD");
    const [severe, setSevere] = useState(false);
    const [toggling, setToggling] = useState<number | null>(null);
    const [saving, setSaving] = useState(false);
    const [error, setError] = useState("");
    const [removing, setRemoving] = useState<ReviewFilterTerm | null>(null);
    const [removeBusy, setRemoveBusy] = useState(false);

    useEffect(() => {
        let active = true;
        void fetchFilterTerms().then((result) => {
            if (active) setTerms(result.ok && Array.isArray(result.data) ? { status: "ready", data: result.data } : { status: "error" });
        });
        return () => { active = false; };
    }, [version]);

    const add = async () => {
        const value = term.trim();
        if (!value) { setError("Lütfen bir kelime yazın."); return; }
        setSaving(true);
        setError("");
        const result = await addFilterTerm(value, matchType, severe);
        setSaving(false);
        if (!result.ok) { setError(result.message); return; }
        setTerm("");
        setSevere(false);
        setVersion((current) => current + 1);
    };

    const toggleSevere = async (item: ReviewFilterTerm) => {
        setToggling(item.id);
        setError("");
        const result = await setFilterTermSevere(item.id, !item.severe);
        setToggling(null);
        if (!result.ok) setError(result.message);
        setVersion((current) => current + 1);
    };

    const remove = async () => {
        if (!removing) return;
        setRemoveBusy(true);
        const result = await deleteFilterTerm(removing.id);
        setRemoveBusy(false);
        setRemoving(null);
        if (!result.ok) setError(result.message);
        setVersion((current) => current + 1);
    };

    return (
        <section className="surface surface-pad">
            <p className="section-caption">Bu listedeki kelimeleri içeren yorumlar yayımlanmaz, incelemeye düşer. "Kesin küfür" işaretli kelime geçen yorum ise size sorulmadan reddedilir; yazan düzeltip yeniden gönderebilir. Değişiklik en geç bir dakika içinde geçerli olur ve daha önce gelen yorumlara dokunmaz.</p>
            <form className="admin-reviews-filters" onSubmit={(event) => { event.preventDefault(); void add(); }}>
                <label className="field" htmlFor={termId}>
                    <span className="field-label">Kelime</span>
                    <input id={termId} className="input" maxLength={100} value={term} onChange={(event) => setTerm(event.target.value)} />
                </label>
                <label className="field">
                    <span className="field-label">Eşleşme</span>
                    <select className="select" value={matchType} onChange={(event) => setMatchType(event.target.value as FilterMatchType)}>
                        {(Object.keys(MATCH_TYPE_LABELS) as FilterMatchType[]).map((value) => <option key={value} value={value}>{MATCH_TYPE_LABELS[value]}</option>)}
                    </select>
                </label>
                <label className="store-check">
                    <input type="checkbox" checked={severe} onChange={(event) => setSevere(event.target.checked)} /> Kesin küfür (sorulmadan reddet)
                </label>
                <button className="button button-primary" type="submit" disabled={saving}>{saving ? "Ekleniyor…" : "Ekle"}</button>
            </form>
            {error && <p className="error-banner" role="alert">{error}</p>}
            {terms.status === "loading" && <p className="section-caption" role="status">Liste yükleniyor…</p>}
            {terms.status === "error" && <p className="error-banner">Kelime listesi yüklenemedi.</p>}
            {terms.status === "ready" && terms.data.length === 0 && <p className="section-caption">Listede kelime yok.</p>}
            {terms.status === "ready" && terms.data.length > 0 && (
                <div className="table-wrap">
                    <table className="data-table">
                        <thead><tr><th>Kelime</th><th>Eşleşme</th><th>Yorum ne olur</th><th>Durum</th><th>Eklenme</th><th>İşlem</th></tr></thead>
                        <tbody>
                            {terms.data.map((item) => (
                                <tr key={item.id}>
                                    <td>{item.term}</td>
                                    <td>{MATCH_TYPE_LABELS[item.matchType] ?? "Diğer"}</td>
                                    <td>{item.severe ? "Sorulmadan reddedilir" : "İncelemeye düşer"}</td>
                                    <td>{item.active ? "Etkin" : "Pasif"}</td>
                                    <td>{formatReviewDate(item.createdAt)}</td>
                                    <td><div className="button-row">
                                        <button className="button button-small" type="button" disabled={toggling === item.id}
                                            onClick={() => { void toggleSevere(item); }}>
                                            {item.severe ? "İncelemeye gönder" : "Kesin küfür yap"}
                                        </button>
                                        <button className="button button-danger button-small" type="button" onClick={() => setRemoving(item)}>Sil</button>
                                    </div></td>
                                </tr>
                            ))}
                        </tbody>
                    </table>
                </div>
            )}
            {removing && (
                <ConfirmDialog title="Kelimeyi sil" confirmLabel="Sil" busyLabel="Siliniyor…" busy={removeBusy}
                    onConfirm={() => { void remove(); }} onCancel={() => setRemoving(null)}>
                    <p>“{removing.term}” listeden çıkarılacak. Emin misiniz?</p>
                </ConfirmDialog>
            )}
        </section>
    );
}
