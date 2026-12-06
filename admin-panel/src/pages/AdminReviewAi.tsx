import { useEffect, useId, useRef, useState } from "react";
import { Link } from "react-router-dom";
import ConfirmDialog from "../components/ConfirmDialog";
import ReviewStars from "../components/reviews/ReviewStars";
import {
    MISMATCH_PAGE_SIZE, MISMATCH_STATE_LABELS, TOPIC_STATUS_LABELS, type MismatchItem, type MismatchPage, type MismatchState,
    type ReviewAnalysis, type Topic, approveTopic, closeTopic, decideMismatch, fetchMismatches, fetchReviewAnalysis, fetchTopics,
    mergeTopic, percent, rejectTopic, renameTopic, setReviewTopics,
} from "../adminReviewAi";
import { formatReviewDate, type ApiResult, type Loadable } from "../reviews";

/** Aynı anda tek istek: çift tıklamada ikinci istek gitmez. */
function useBusy() {
    const ref = useRef(false);
    const [busy, setBusy] = useState(false);
    const run = async <T,>(job: () => Promise<ApiResult<T>>): Promise<ApiResult<T> | null> => {
        if (ref.current) return null;
        ref.current = true;
        setBusy(true);
        try {
            return await job();
        } finally {
            ref.current = false;
            setBusy(false);
        }
    };
    return { busy, run };
}

// ---- Çelişki kuyruğu -------------------------------------------------------------------------------

/**
 * Yapay zekânın "yıldız ile metin çelişiyor olabilir" dediği yorumlar. Bekleyenler ortalamaya sayılır; yönetici
 * "Çelişki var" derse yıldız ortalamadan çıkar (yorum yayında kalır, müşteri not görmez). Kararlar eğitim verisi
 * olarak saklanır. Yorum yönetici bakarken değiştiyse sunucu 409 döner ve liste yenilenir.
 */
export function MismatchQueue() {
    const stateId = useId();
    const [state, setState] = useState<MismatchState>("QUEUE");
    const [page, setPage] = useState(0);
    const [list, setList] = useState<Loadable<MismatchPage>>({ status: "loading" });
    const [version, setVersion] = useState(0);
    const [error, setError] = useState("");
    const [editing, setEditing] = useState<number | null>(null);
    const { busy, run } = useBusy();

    useEffect(() => {
        let active = true;
        void fetchMismatches(state, page).then((result) => {
            if (!active) return;
            setList(result.ok ? { status: "ready", data: result.data } : { status: "error" });
        });
        return () => { active = false; };
    }, [state, page, version]);

    const decide = async (item: MismatchItem, decision: "MISMATCH" | "NO_MISMATCH") => {
        setError("");
        const result = await run(() => decideMismatch(item.reviewId, decision, item.inputHash));
        if (!result) return;
        if (!result.ok) setError(result.message);
        setVersion((v) => v + 1);
    };

    const pages = list.status === "ready" ? Math.max(1, Math.ceil(list.data.total / MISMATCH_PAGE_SIZE)) : 1;

    return (
        <section className="surface surface-pad">
            <div className="admin-reviews-filters">
                <label className="field" htmlFor={stateId}>
                    <span className="field-label">Liste</span>
                    <select id={stateId} className="select" value={state} onChange={(e) => { setState(e.target.value as MismatchState); setPage(0); }}>
                        {(Object.keys(MISMATCH_STATE_LABELS) as MismatchState[]).map((s) => <option key={s} value={s}>{MISMATCH_STATE_LABELS[s]}</option>)}
                    </select>
                </label>
            </div>
            <p className="section-caption">
                Yapay zekânın çelişkili bulduğu her yorum buraya gelir ve siz karar verene kadar ortalamaya sayılır.
                "Çelişki var" derseniz yıldızı ortalamadan çıkar. Yorum her durumda yayında kalır.
            </p>
            {error && <p className="error-banner" role="alert">{error}</p>}
            {list.status === "loading" && <p className="section-caption" role="status">Yükleniyor…</p>}
            {list.status === "error" && <p className="error-banner" role="alert">Liste yüklenemedi.</p>}
            {list.status === "ready" && list.data.items.length === 0 && <p className="section-caption">Bu listede yorum yok.</p>}
            {list.status === "ready" && list.data.items.length > 0 && (
                <ul className="ai-queue">
                    {list.data.items.map((item) => (
                        <li key={item.reviewId} className="ai-queue-item">
                            <div className="ai-queue-head">
                                <ReviewStars rating={item.rating} />
                                <Link to={`/admin/products/${item.productId}/edit`}>{item.productName}</Link>
                                <span className="section-caption">Yorum #{item.reviewId} · {formatReviewDate(item.analyzedAt)}</span>
                            </div>
                            <p className="admin-review-text">{item.text}</p>
                            <p className="section-caption">
                                Çelişki modeli: {percent(item.mismatchScore)} · Metin olumlu: {percent(item.sentimentPositive)}
                            </p>
                            <div className="button-row">
                                {item.state !== "ADMIN_MISMATCH" && item.state !== "EXCLUDED" && (
                                    <button type="button" className="button button-danger button-small" disabled={busy}
                                        onClick={() => { void decide(item, "MISMATCH"); }}>Çelişki var (sayma)</button>
                                )}
                                {item.state !== "ADMIN_OK" && (
                                    <button type="button" className="button button-primary button-small" disabled={busy}
                                        onClick={() => { void decide(item, "NO_MISMATCH"); }}>Çelişki yok (say)</button>
                                )}
                                {item.state === "EXCLUDED" && (
                                    <button type="button" className="button button-quiet button-small" disabled={busy}
                                        onClick={() => { void decide(item, "MISMATCH"); }}>Doğru, çıkarılsın</button>
                                )}
                                <button type="button" className="button button-quiet button-small" aria-expanded={editing === item.reviewId}
                                    onClick={() => setEditing(editing === item.reviewId ? null : item.reviewId)}>Konuları düzelt</button>
                            </div>
                            {editing === item.reviewId && <ReviewTopicEditor reviewId={item.reviewId} onDone={() => setEditing(null)} />}
                        </li>
                    ))}
                </ul>
            )}
            {pages > 1 && (
                <div className="button-row">
                    <button type="button" className="button button-quiet button-small" disabled={page === 0} onClick={() => setPage(page - 1)}>Önceki</button>
                    <span className="section-caption">Sayfa {page + 1} / {pages}</span>
                    <button type="button" className="button button-quiet button-small" disabled={page + 1 >= pages} onClick={() => setPage(page + 1)}>Sonraki</button>
                </div>
            )}
        </section>
    );
}

// ---- Bir yorumun konuları ---------------------------------------------------------------------------

/** Yorumun konularını elle düzeltir. Düzeltme bu metin için kalıcıdır (yapay zekâ üzerine yazmaz) ve eğitim verisi olur. */
export function ReviewTopicEditor({ reviewId, onDone }: { reviewId: number; onDone?: () => void }) {
    const [analysis, setAnalysis] = useState<Loadable<ReviewAnalysis>>({ status: "loading" });
    const [topics, setTopics] = useState<Topic[]>([]);
    const [selected, setSelected] = useState<Set<number>>(new Set());
    const [message, setMessage] = useState("");
    const [error, setError] = useState("");
    const [version, setVersion] = useState(0);
    const { busy, run } = useBusy();

    useEffect(() => {
        let active = true;
        void Promise.all([fetchReviewAnalysis(reviewId), fetchTopics()]).then(([a, t]) => {
            if (!active) return;
            if (!a.ok) { setAnalysis({ status: "error" }); setError(a.message); return; }
            setAnalysis({ status: "ready", data: a.data });
            setSelected(new Set(a.data.topics.map((x) => x.id)));
            if (t.ok) setTopics(t.data.filter((x) => x.status === "ACTIVE"));
        });
        return () => { active = false; };
    }, [reviewId, version]);

    if (analysis.status === "loading") return <p className="section-caption" role="status">Yükleniyor…</p>;
    if (analysis.status === "error") return <p className="error-banner" role="alert">{error || "Yorum yüklenemedi."}</p>;

    const toggle = (id: number) => setSelected((current) => {
        const next = new Set(current);
        if (next.has(id)) next.delete(id); else next.add(id);
        return next;
    });

    const save = async () => {
        setError("");
        setMessage("");
        const result = await run(() => setReviewTopics(reviewId, [...selected], analysis.data.inputHash));
        if (!result) return;
        if (!result.ok) { setError(result.message); setVersion((v) => v + 1); return; }
        setMessage("Konular kaydedildi.");
        onDone?.();
    };

    return (
        <div className="ai-topic-editor">
            {!onDone && <p className="admin-review-text">{analysis.data.text}</p>}
            {analysis.data.topicsFixed && <p className="section-caption">Bu yorumun konuları daha önce elle düzeltilmiş.</p>}
            <fieldset className="ai-topic-options">
                <legend className="field-label">Yorum #{reviewId} konuları</legend>
                {topics.map((t) => (
                    <label key={t.id} className="ai-topic-option">
                        <input type="checkbox" checked={selected.has(t.id)} onChange={() => toggle(t.id)} /> {t.name}
                    </label>
                ))}
            </fieldset>
            {error && <p className="error-banner" role="alert">{error}</p>}
            {message && <p className="section-caption" role="status">{message}</p>}
            <div className="button-row">
                <button type="button" className="button button-primary button-small" disabled={busy} onClick={() => { void save(); }}>Kaydet</button>
                {onDone && <button type="button" className="button button-quiet button-small" onClick={onDone}>Vazgeç</button>}
            </div>
        </div>
    );
}

// ---- Konu yönetimi ----------------------------------------------------------------------------------

type Dialog = { kind: "close" | "reject"; topic: Topic } | { kind: "merge"; topic: Topic; targetId: number } | null;

/**
 * Konular: yapay zekâ önerileri (onayla / reddet), açık konular (yeniden adlandır, kapat, birleştir) ve tek bir yorumun
 * konusunu düzeltme. Önerilen konu onaylanana kadar müşteriye görünmez. Kapatmak silmez: konu müşteriden gizlenir,
 * bağlar saklanır.
 */
export function TopicManager() {
    const [list, setList] = useState<Loadable<Topic[]>>({ status: "loading" });
    const [version, setVersion] = useState(0);
    const [error, setError] = useState("");
    const [renaming, setRenaming] = useState<{ id: number; name: string } | null>(null);
    const [mergeTarget, setMergeTarget] = useState<Record<number, number>>({});
    const [dialog, setDialog] = useState<Dialog>(null);
    const [reviewNo, setReviewNo] = useState("");
    const [reviewOpen, setReviewOpen] = useState<number | null>(null);
    const reviewNoId = useId();
    const { busy, run } = useBusy();

    useEffect(() => {
        let active = true;
        void fetchTopics().then((result) => {
            if (active) setList(result.ok ? { status: "ready", data: result.data } : { status: "error" });
        });
        return () => { active = false; };
    }, [version]);

    const act = async (job: () => Promise<ApiResult<Topic>>) => {
        setError("");
        const result = await run(job);
        if (!result) return false;
        if (!result.ok) setError(result.message);
        setVersion((v) => v + 1);
        return result.ok;
    };

    const confirm = async () => {
        if (!dialog) return;
        const d = dialog;
        await act(() => {
            if (d.kind === "merge") return mergeTopic(d.topic.id, d.targetId);
            return d.kind === "close" ? closeTopic(d.topic.id) : rejectTopic(d.topic.id);
        });
        setDialog(null);
    };

    const saveRename = async () => {
        if (!renaming) return;
        if (await act(() => renameTopic(renaming.id, renaming.name.trim()))) setRenaming(null);
    };

    if (list.status === "loading") return <p className="section-caption" role="status">Yükleniyor…</p>;
    if (list.status === "error") return <p className="error-banner" role="alert">Konular yüklenemedi.</p>;

    const proposed = list.data.filter((t) => t.status === "PROPOSED");
    const open = list.data.filter((t) => t.status === "ACTIVE");
    const closed = list.data.filter((t) => t.status === "CLOSED" || t.status === "REJECTED");
    const nameOf = (id: number | null) => list.data.find((t) => t.id === id)?.name ?? "";

    return (
        <>
            {error && <p className="error-banner" role="alert">{error}</p>}

            <section className="surface surface-pad">
                <h2 className="section-title">Yapay zekâ önerileri ({proposed.length})</h2>
                <p className="section-caption">Onaylanan konu müşterinin süzgecinde görünür. Reddedilen konu bir daha önerilmez.</p>
                {proposed.length === 0 ? <p className="section-caption">Bekleyen öneri yok.</p> : (
                    <div className="table-wrap">
                        <table className="data-table">
                            <thead><tr><th>Ad</th><th>Anahtar sözcükler</th><th>Ürün türü</th><th>Yorum</th><th /></tr></thead>
                            <tbody>
                                {proposed.map((t) => (
                                    <tr key={t.id}>
                                        <td>{t.name}</td>
                                        <td>{t.keywords ?? "—"}</td>
                                        <td>{t.productTypes ?? "—"}</td>
                                        <td>{t.reviewCount}</td>
                                        <td className="button-row">
                                            <button type="button" className="button button-primary button-small" disabled={busy} onClick={() => { void act(() => approveTopic(t.id)); }}>Onayla</button>
                                            <button type="button" className="button button-quiet button-small" disabled={busy} onClick={() => setRenaming({ id: t.id, name: t.name })}>Adını değiştir</button>
                                            <button type="button" className="button button-danger button-small" disabled={busy} onClick={() => setDialog({ kind: "reject", topic: t })}>Reddet</button>
                                        </td>
                                    </tr>
                                ))}
                            </tbody>
                        </table>
                    </div>
                )}
            </section>

            <section className="surface surface-pad">
                <h2 className="section-title">Açık konular ({open.length})</h2>
                <div className="table-wrap">
                    <table className="data-table">
                        <thead><tr><th>Ad</th><th>Yorum</th><th>Birleştir</th><th /></tr></thead>
                        <tbody>
                            {open.map((t) => (
                                <tr key={t.id}>
                                    <td>{t.name}</td>
                                    <td>{t.reviewCount}</td>
                                    <td>
                                        <select className="select" aria-label={`${t.name} konusunu şununla birleştir`} value={mergeTarget[t.id] ?? ""}
                                            onChange={(e) => setMergeTarget({ ...mergeTarget, [t.id]: Number(e.target.value) })}>
                                            <option value="">Seçin…</option>
                                            {open.filter((o) => o.id !== t.id).map((o) => <option key={o.id} value={o.id}>{o.name}</option>)}
                                        </select>{" "}
                                        <button type="button" className="button button-quiet button-small" disabled={busy || !mergeTarget[t.id]}
                                            onClick={() => { const targetId = mergeTarget[t.id]; if (targetId) setDialog({ kind: "merge", topic: t, targetId }); }}>Birleştir</button>
                                    </td>
                                    <td className="button-row">
                                        <button type="button" className="button button-quiet button-small" disabled={busy} onClick={() => setRenaming({ id: t.id, name: t.name })}>Adını değiştir</button>
                                        <button type="button" className="button button-danger button-small" disabled={busy} onClick={() => setDialog({ kind: "close", topic: t })}>Kapat</button>
                                    </td>
                                </tr>
                            ))}
                        </tbody>
                    </table>
                </div>
            </section>

            <section className="surface surface-pad">
                <h2 className="section-title">Bir yorumun konusunu düzelt</h2>
                <form className="admin-reviews-filters" onSubmit={(e) => { e.preventDefault(); const n = Number(reviewNo); setReviewOpen(Number.isSafeInteger(n) && n > 0 ? n : null); }}>
                    <label className="field" htmlFor={reviewNoId}>
                        <span className="field-label">Yorum no</span>
                        <input id={reviewNoId} className="input" inputMode="numeric" value={reviewNo} onChange={(e) => setReviewNo(e.target.value.replace(/\D/g, ""))} />
                    </label>
                    <button type="submit" className="button button-quiet">Aç</button>
                </form>
                {reviewOpen && <ReviewTopicEditor key={reviewOpen} reviewId={reviewOpen} />}
            </section>

            {closed.length > 0 && (
                <section className="surface surface-pad">
                    <details>
                        <summary className="section-title">Kapalı ve reddedilen konular ({closed.length})</summary>
                        <ul>
                            {closed.map((t) => (
                                <li key={t.id}>{t.name} · {TOPIC_STATUS_LABELS[t.status]}{t.mergedInto ? ` → ${nameOf(t.mergedInto)}` : ""}</li>
                            ))}
                        </ul>
                    </details>
                </section>
            )}

            {renaming && (
                <ConfirmDialog title="Konunun adını değiştir" confirmLabel="Kaydet" busyLabel="Kaydediliyor…" busy={busy}
                    onConfirm={() => { void saveRename(); }} onCancel={() => setRenaming(null)}>
                    <label className="field">
                        <span className="field-label">Yeni ad (2-60 karakter)</span>
                        <input className="input" maxLength={60} value={renaming.name} onChange={(e) => setRenaming({ ...renaming, name: e.target.value })} />
                    </label>
                </ConfirmDialog>
            )}
            {dialog && (
                <ConfirmDialog
                    title={dialog.kind === "close" ? "Konuyu kapat" : dialog.kind === "reject" ? "Öneriyi reddet" : "Konuları birleştir"}
                    confirmLabel={dialog.kind === "close" ? "Kapat" : dialog.kind === "reject" ? "Reddet" : "Birleştir"}
                    busyLabel="İşleniyor…" busy={busy} onConfirm={() => { void confirm(); }} onCancel={() => setDialog(null)}>
                    <p>
                        {dialog.kind === "close" && `"${dialog.topic.name}" müşteri süzgecinden kalkar. Yorumlar silinmez.`}
                        {dialog.kind === "reject" && `"${dialog.topic.name}" önerisi reddedilir ve bir daha önerilmez.`}
                        {dialog.kind === "merge" && `"${dialog.topic.name}" konusundaki yorumlar "${nameOf(dialog.targetId)}" konusuna taşınır, "${dialog.topic.name}" kapanır.`}
                    </p>
                </ConfirmDialog>
            )}
        </>
    );
}
