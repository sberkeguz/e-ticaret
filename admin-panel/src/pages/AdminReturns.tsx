import { useCallback, useEffect, useRef, useState } from "react";
import { apiFetch } from "../api";
import type { ApiError } from "../types/api";
import {
    RETURN_STATUS_BADGE, RETURN_STATUS_LABEL, RETURNS_CHANGED_EVENT,
    type AdminReturnPage, type ReturnRequestView, type ReturnStatus,
} from "../types/returns";

const PAGE_SIZE = 20;

const money = (value: number | string | null | undefined): string => Number(value || 0).toLocaleString("tr-TR", { style: "currency", currency: "TRY" });
const when = (value: string): string => new Date(value).toLocaleString("tr-TR", { dateStyle: "short", timeStyle: "short" });

const FILTERS: { value: ReturnStatus | "ALL"; label: string }[] = [
    { value: "REQUESTED", label: "Bekleyen" },
    { value: "APPROVED", label: "Onaylanan (para bekliyor)" },
    { value: "REFUNDED", label: "Para iade edildi" },
    { value: "REJECTED", label: "Reddedilen" },
    { value: "ALL", label: "Tümü" },
];

type Action = "APPROVE" | "REJECT" | "REFUNDED";

/**
 * Yönetici: iade talepleri. Bekleyeni onaylar ya da (sebep yazarak) reddeder. Onaylanan talebin parasını iyzico
 * panelinden kendisi iade eder, sonra burada "Para iade edildi" der. Site para iadesi yapmaz.
 */
export default function AdminReturns() {
    const [status, setStatus] = useState<ReturnStatus | "ALL">("REQUESTED");
    const [page, setPage] = useState(0);
    const [data, setData] = useState<AdminReturnPage | null>(null);
    const [error, setError] = useState("");
    const [notes, setNotes] = useState<Record<number, string>>({});
    const [busy, setBusy] = useState<number | null>(null);
    const busyRef = useRef(false);

    const load = useCallback(async () => {
        const response = await apiFetch(`/api/admin/returns?status=${status}&page=${page}&size=${PAGE_SIZE}`);
        if (!response.ok) throw new Error("İade talepleri yüklenemedi.");
        return await response.json() as AdminReturnPage;
    }, [status, page]);

    useEffect(() => {
        let active = true;
        load()
            .then((loaded) => { if (active) { setData(loaded); setError(""); } })
            .catch((e: Error) => { if (active) setError(e.message); });
        return () => { active = false; };
    }, [load]);

    const act = async (request: ReturnRequestView, action: Action) => {
        if (busyRef.current) return;
        const note = (notes[request.id] ?? "").trim();
        if (action === "REJECT" && !note) { setError(`#${request.id}: Reddetmek için müşteriye gösterilecek bir sebep yazın.`); return; }
        if (action === "REFUNDED" && !window.confirm(`${money(request.amount)} tutarını iyzico panelinden iade ettiniz mi? Bu işaret geri alınamaz.`)) return;
        busyRef.current = true;
        setBusy(request.id);
        setError("");
        try {
            const response = await apiFetch(`/api/admin/returns/${request.id}`, {
                method: "POST",
                body: JSON.stringify({ action, note: note || null }),
            });
            if (!response.ok) {
                const body: Partial<ApiError> | null = await response.json().catch(() => null);
                throw new Error(`#${request.id}: ${body?.message || "İşlem yapılamadı."}`);
            }
            setNotes((current) => ({ ...current, [request.id]: "" }));
            window.dispatchEvent(new Event(RETURNS_CHANGED_EVENT));
            const reloaded = await load();
            // Son sayfanın son talebi işlendiyse bir önceki sayfaya geç (boş sayfada kalınmaz).
            if (reloaded.items.length === 0 && page > 0) {
                setData(null);
                setPage(Math.max(0, Math.ceil(reloaded.total / PAGE_SIZE) - 1));
            } else {
                setData(reloaded);
            }
        } catch (actError) {
            setError((actError as Error).message);
        } finally {
            busyRef.current = false;
            setBusy(null);
        }
    };

    const pages = data ? Math.max(1, Math.ceil(data.total / PAGE_SIZE)) : 1;

    return (
        <>
            <div className="page-heading">
                <div>
                    <div className="eyebrow">MÜŞTERİ HİZMETLERİ</div>
                    <h1 className="page-title">İade talepleri</h1>
                    <p className="page-subtitle">Talepleri onaylayın ya da reddedin. Para iadesini iyzico panelinden yapıp burada işaretleyin; site otomatik iade yapmaz.</p>
                </div>
            </div>

            <section className="surface surface-pad">
                <div className="toolbar">
                    <label className="field admin-returns-filter">
                        <span className="field-label">Durum</span>
                        <select className="select" value={status} onChange={(event) => { setStatus(event.target.value as ReturnStatus | "ALL"); setPage(0); setData(null); }}>
                            {FILTERS.map((filter) => <option key={filter.value} value={filter.value}>{filter.label}</option>)}
                        </select>
                    </label>
                    {data && <span className="section-caption">{data.total} talep</span>}
                </div>

                {error && <p className="error-banner" role="alert">{error}</p>}
                {!data ? <p className="section-caption">Yükleniyor…</p> : data.items.length === 0 ? (
                    <p className="section-caption">Bu durumda iade talebi yok.</p>
                ) : (
                    <ul className="admin-return-list">
                        {data.items.map((request) => (
                            <li className="admin-return" key={request.id} aria-label={`İade talebi #${request.id}`}>
                                <div className="admin-return-head">
                                    <b>Talep #{request.id} · Sipariş #{request.orderId}</b>
                                    <span className={`badge ${RETURN_STATUS_BADGE[request.status]}`}>{RETURN_STATUS_LABEL[request.status]}</span>
                                    <span className="section-caption">{when(request.createdAt)}</span>
                                    <b className="admin-return-amount">{money(request.amount)}</b>
                                </div>
                                <ul className="order-return-items">
                                    {request.items.map((item) => (
                                        <li key={item.orderItemId}>{item.productName} × {item.quantity} ({money(item.price)})</li>
                                    ))}
                                </ul>
                                <p className="admin-return-reason"><span className="field-label">Müşterinin sebebi</span><br />{request.reason}</p>
                                {request.adminNote && <p className="section-caption">Not: {request.adminNote}</p>}

                                {(request.status === "REQUESTED" || request.status === "APPROVED") && (
                                    <div className="admin-return-actions">
                                        <input
                                            className="input"
                                            aria-label={`Talep #${request.id} için not`}
                                            placeholder={request.status === "REQUESTED" ? "Müşteriye not (ret için zorunlu)" : "Not (isteğe bağlı)"}
                                            maxLength={500}
                                            value={notes[request.id] ?? ""}
                                            disabled={busy === request.id}
                                            onChange={(event) => setNotes({ ...notes, [request.id]: event.target.value })}
                                        />
                                        {request.status === "REQUESTED" ? (
                                            <>
                                                <button type="button" className="button button-primary button-small" disabled={busy === request.id} onClick={() => { void act(request, "APPROVE"); }}>Onayla</button>
                                                <button type="button" className="button button-quiet button-small" disabled={busy === request.id} onClick={() => { void act(request, "REJECT"); }}>Reddet</button>
                                            </>
                                        ) : (
                                            <button type="button" className="button button-primary button-small" disabled={busy === request.id} onClick={() => { void act(request, "REFUNDED"); }}>Para iade edildi</button>
                                        )}
                                    </div>
                                )}
                            </li>
                        ))}
                    </ul>
                )}

                {data && pages > 1 && (
                    <nav className="pager" aria-label="Sayfalar">
                        <button type="button" className="button button-quiet button-small" disabled={page === 0} onClick={() => { setPage(page - 1); setData(null); }}>Önceki</button>
                        <span className="section-caption">Sayfa {page + 1} / {pages}</span>
                        <button type="button" className="button button-quiet button-small" disabled={page + 1 >= pages} onClick={() => { setPage(page + 1); setData(null); }}>Sonraki</button>
                    </nav>
                )}
            </section>
        </>
    );
}
