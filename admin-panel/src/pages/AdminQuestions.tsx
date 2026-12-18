import { useEffect, useState } from "react";
import { Link } from "react-router-dom";
import {
    ANSWER_MAX, FILTER_REASON_LABEL, type AdminQuestion, type AdminQuestionPage, type QuestionStatus, answerQuestion, fetchAdminQuestions, formatDate,
    rejectQuestion, sendOffensiveVerdict,
} from "../questions";
import { QUESTIONS_CHANGED_EVENT } from "../components/PendingQuestionsBadge";
import "../reviews.css";

const STATUS_LABEL: Record<QuestionStatus, string> = { PENDING: "Cevap bekliyor", PUBLISHED: "Yayında", REJECTED: "Reddedildi" };
const STATUS_BADGE: Record<QuestionStatus, string> = { PENDING: "badge-amber", PUBLISHED: "badge-green", REJECTED: "badge-red" };

/**
 * Admin soru-cevap ekranı: bekleyen soruları cevaplar (cevap = yayın), reddeder; yayındaki cevabı düzeltir ya
 * da kaldırır. Soru, cevap yazılana kadar mağazada görünmez.
 */
export default function AdminQuestions() {
    const [status, setStatus] = useState<QuestionStatus>("PENDING");
    const [page, setPage] = useState(0);
    const [data, setData] = useState<AdminQuestionPage | null>(null);
    const [error, setError] = useState("");
    const [drafts, setDrafts] = useState<Record<number, string>>({});
    const [busy, setBusy] = useState<number | null>(null);
    /** 409 alınan sorular: yenilenen listede başka yöneticinin yaptığı değişiklik taslağın yanında gösterilir. */
    const [conflicts, setConflicts] = useState<Record<number, true>>({});

    const [reloadKey, setReloadKey] = useState(0);

    useEffect(() => {
        let active = true;
        void fetchAdminQuestions(status, page).then((result) => {
            if (!active) return;
            // Başarılı yenileme hatayı silmez: 409 uyarısı liste yenilendikten sonra da görünür kalmalı.
            if (result.ok) setData(result.data);
            else setError(result.message);
        });
        return () => { active = false; };
    }, [status, page, reloadKey]);

    async function act(q: AdminQuestion, action: "answer" | "reject") {
        const id = q.id;
        if (busy !== null) return;
        if (action === "reject" && !window.confirm("Bu soru mağazada görünmeyecek. Emin misiniz?")) return;
        setBusy(id);
        setError("");
        const result = action === "answer"
            ? await answerQuestion(id, (drafts[id] ?? q.answer ?? "").trim(), q.version)
            : await rejectQuestion(id, q.version);
        setBusy(null);
        if (!result.ok) {
            setError(result.message);
            // Başka admin değiştirdiyse güncel hâli göster; yazılan taslak kaybolmaz.
            if (result.status === 409) {
                setConflicts((c) => ({ ...c, [id]: true }));
                setReloadKey((k) => k + 1);
            }
            return;
        }
        setDrafts((d) => { const next = { ...d }; delete next[id]; return next; });
        setConflicts((c) => { const next = { ...c }; delete next[id]; return next; });
        window.dispatchEvent(new Event(QUESTIONS_CHANGED_EVENT));
        setReloadKey((k) => k + 1);
    }

    /** Yalnızca kararı saklar; soru listede kalır, yazılan taslak ve sürüm değişmez. */
    async function giveVerdict(q: AdminQuestion, offensive: boolean) {
        if (busy !== null || q.offensiveVerdict === offensive) return;
        setBusy(q.id);
        setError("");
        const result = await sendOffensiveVerdict(q.id, offensive);
        setBusy(null);
        if (!result.ok) {
            setError(result.message);
            return;
        }
        setData((d) => d && { ...d, items: d.items.map((x) => (x.id === q.id ? { ...x, offensiveVerdict: offensive } : x)) });
    }

    function showServerVersion(id: number) {
        setDrafts((d) => { const next = { ...d }; delete next[id]; return next; });
        setConflicts((c) => { const next = { ...c }; delete next[id]; return next; });
    }

    const totalPages = data ? Math.max(1, Math.ceil(data.total / data.size)) : 1;

    return (
        <>
            <div className="page-heading">
                <div>
                    <div className="eyebrow">MÜŞTERİ HİZMETLERİ</div>
                    <h1 className="page-title">Ürün soruları</h1>
                    <p className="page-subtitle">Müşterilerin ürünlerle ilgili sorularını cevaplayın. Soru, siz cevaplayınca cevabıyla birlikte ürün sayfasında yayınlanır.</p>
                </div>
            </div>
            <section className="surface surface-pad">
                <div className="toolbar">
                    <label className="field admin-returns-filter">
                        <span className="field-label">Durum</span>
                        <select className="select" value={status} onChange={(event) => { setStatus(event.target.value as QuestionStatus); setPage(0); setData(null); setError(""); setConflicts({}); }}>
                            <option value="PENDING">Cevap bekleyenler</option>
                            <option value="PUBLISHED">Yayında</option>
                            <option value="REJECTED">Reddedilenler</option>
                        </select>
                    </label>
                    {data && <span className="section-caption">{data.total} soru</span>}
                </div>

                {error && <p className="error-banner" role="alert">{error}</p>}
                {!data ? <p className="section-caption">Yükleniyor…</p> : data.items.length === 0 ? (
                    <p className="section-caption">Bu durumda soru yok.</p>
                ) : (
                    <ul className="question-list">
                        {data.items.map((q) => {
                            const draft = drafts[q.id] ?? q.answer ?? "";
                            return (
                                <li className="question-item" key={q.id} aria-label={`Soru #${q.id}`}>
                                    <div className="toolbar">
                                        <Link to={`/product/${q.productId}`} target="_blank" rel="noreferrer">{q.productName}</Link>
                                        <span className={`badge ${STATUS_BADGE[q.status]}`}>{STATUS_LABEL[q.status]}</span>
                                    </div>
                                    {q.filterReasons.length > 0 && (
                                        <div className="toolbar" aria-label="Soru etiketleri">
                                            {q.filterReasons.map((r) => (
                                                <span key={r} className="badge badge-red">{FILTER_REASON_LABEL[r] ?? r}</span>
                                            ))}
                                        </div>
                                    )}
                                    <p className="question-text"><b>Soru:</b> {q.question}</p>
                                    {(q.offensiveScore !== null || q.offensiveVerdict !== null) && (
                                        <div className="toolbar" role="group" aria-label="Küfür kararı">
                                            <span className="section-caption">
                                                {q.filterReasons.includes("AI_OFFENSIVE")
                                                    ? "Yapay zekâ küfür olabileceğini düşünüyor. Sizce küfür var mı?"
                                                    // Etiket yalnız bekleyen soruya konur; karardan sonra gelen yüksek puan etiketsiz kalır.
                                                    : q.status === "PENDING" ? "Yapay zekâ küfür bulmadı. Yanıldıysa işaretleyin:"
                                                        : "Sizce bu soruda küfür var mı?"}
                                            </span>
                                            <button className="button button-quiet" type="button" aria-pressed={q.offensiveVerdict === true}
                                                    disabled={busy !== null} onClick={() => { void giveVerdict(q, true); }}>
                                                {q.offensiveVerdict === true ? "✓ Küfür var" : "Küfür var"}
                                            </button>
                                            <button className="button button-quiet" type="button" aria-pressed={q.offensiveVerdict === false}
                                                    disabled={busy !== null} onClick={() => { void giveVerdict(q, false); }}>
                                                {q.offensiveVerdict === false ? "✓ Küfür yok" : "Küfür yok"}
                                            </button>
                                            {q.offensiveVerdict !== null && <span className="section-caption">Kaydedildi</span>}
                                        </div>
                                    )}
                                    <p className="section-caption">
                                        {q.askerName}{q.userId === null ? "" : ` (üye #${q.userId})`} · {formatDate(q.askedAt)}
                                    </p>
                                    {conflicts[q.id] && (
                                        <div className="error-banner" role="note" aria-label="Başka yöneticinin değişikliği">
                                            <p><b>Başka bir yönetici bu soruyu değiştirdi.</b> Şu anki durum: {STATUS_LABEL[q.status]}.</p>
                                            <p>Şu anki cevap: {q.answer ?? "(cevap yok)"}</p>
                                            {drafts[q.id] !== undefined && (
                                                <>
                                                    <p>Aşağıdaki kutuda sizin taslağınız duruyor. Kaydetmeden önce karşılaştırın.</p>
                                                    <button className="button button-quiet" type="button" onClick={() => showServerVersion(q.id)}>
                                                        Taslağımı bırak, şu anki cevabı göster
                                                    </button>
                                                </>
                                            )}
                                        </div>
                                    )}
                                    <label className="field">
                                        <span className="field-label">{q.status === "PUBLISHED" ? "Cevap (düzeltebilirsiniz)" : "Cevabınız"}</span>
                                        <textarea className="textarea" value={draft} maxLength={ANSWER_MAX} disabled={busy === q.id}
                                                  onChange={(event) => setDrafts((d) => ({ ...d, [q.id]: event.target.value }))} />
                                    </label>
                                    <div className="review-actions">
                                        <button className="button button-primary" type="button" disabled={busy !== null || draft.trim().length < 2}
                                                onClick={() => { void act(q, "answer"); }}>
                                            {q.status === "PUBLISHED" ? "Cevabı güncelle" : "Cevapla ve yayınla"}
                                        </button>
                                        {q.status !== "REJECTED" && (
                                            <button className="button button-quiet" type="button" disabled={busy !== null}
                                                    onClick={() => { void act(q, "reject"); }}>
                                                {q.status === "PUBLISHED" ? "Yayından kaldır" : "Reddet"}
                                            </button>
                                        )}
                                    </div>
                                </li>
                            );
                        })}
                    </ul>
                )}

                {data && totalPages > 1 && (
                    <div className="review-actions">
                        <button className="button button-quiet" type="button" disabled={page === 0} onClick={() => setPage(page - 1)}>Önceki</button>
                        <span className="section-caption">{page + 1} / {totalPages}</span>
                        <button className="button button-quiet" type="button" disabled={page + 1 >= totalPages} onClick={() => setPage(page + 1)}>Sonraki</button>
                    </div>
                )}
            </section>
        </>
    );
}
