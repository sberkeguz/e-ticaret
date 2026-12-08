import { useCallback, useEffect, useRef, useState, type FormEvent } from "react";
import { apiFetch } from "../api";
import { guestFetch } from "../guestOrders";
import type { ApiError } from "../types/api";
import {
    RETURN_REASON_MAX, RETURN_REASON_MIN, RETURN_STATUS_BADGE, RETURN_STATUS_LABEL,
    type OrderReturns as OrderReturnsData, type ReturnRequestView,
} from "../types/returns";

const money = (value: number | string | null | undefined): string => Number(value || 0).toLocaleString("tr-TR", { style: "currency", currency: "TRY" });
const formatDate = (value: string): string => new Date(value).toLocaleString("tr-TR", { dateStyle: "long" });

const STATUS_NOTE: Record<ReturnRequestView["status"], string> = {
    REQUESTED: "Talebiniz inceleniyor.",
    APPROVED: "Talebiniz onaylandı. Para iadeniz yapıldığında burada görünecek.",
    REJECTED: "Talebiniz reddedildi.",
    REFUNDED: "Para iadeniz yapıldı. Tutarın kartınıza yansıması bankanıza göre birkaç gün sürebilir.",
};

/**
 * Sipariş ayrıntısındaki iade bölümü: önceki talepler ve (uygunsa) yeni talep formu. guestToken verilirse misafir
 * ucundan (takip anahtarıyla) çalışır. Teslim edilmemiş ve talebi olmayan siparişte hiçbir şey göstermez.
 */
export default function OrderReturns({ orderId, guestToken, delivered }: { orderId: number; guestToken?: string; delivered: boolean }) {
    const [data, setData] = useState<OrderReturnsData | null>(null);
    const [loadError, setLoadError] = useState("");
    const [open, setOpen] = useState(false);
    const [quantities, setQuantities] = useState<Record<number, number>>({});
    const [reason, setReason] = useState("");
    const [error, setError] = useState("");
    const [success, setSuccess] = useState("");
    const [sending, setSending] = useState(false);
    const sendingRef = useRef(false);
    const path = guestToken ? `/api/guest/orders/${orderId}/returns` : `/api/orders/${orderId}/returns`;

    const call = useCallback((options: RequestInit = {}) =>
        guestToken ? guestFetch(path, guestToken, options) : apiFetch(path, options), [path, guestToken]);

    const load = useCallback(async () => {
        const response = await call();
        if (!response.ok) throw new Error("İade bilgisi yüklenemedi.");
        return await response.json() as OrderReturnsData;
    }, [call]);

    useEffect(() => {
        let active = true;
        load()
            .then((loaded) => { if (active) setData(loaded); })
            .catch((e: Error) => { if (active) setLoadError(e.message); });
        return () => { active = false; };
    }, [load]);

    if (loadError) return delivered ? <p className="error-banner" role="alert">{loadError}</p> : null;
    if (!data) return null;
    if (!delivered && data.requests.length === 0) return null;

    const selected = data.items.filter((item) => (quantities[item.orderItemId] ?? 0) > 0);
    const total = selected.reduce((sum, item) => sum + Number(item.price) * (quantities[item.orderItemId] ?? 0), 0);

    const submit = async (event: FormEvent<HTMLFormElement>) => {
        event.preventDefault();
        if (sendingRef.current) return;
        const text = reason.trim();
        if (selected.length === 0) { setError("İade etmek istediğiniz ürünü ve adedini seçin."); return; }
        if (text.length < RETURN_REASON_MIN) { setError(`İade sebebini yazın (en az ${RETURN_REASON_MIN} karakter).`); return; }
        if (text.length > RETURN_REASON_MAX) { setError(`İade sebebi en çok ${RETURN_REASON_MAX} karakter olabilir.`); return; }
        sendingRef.current = true;
        setSending(true);
        setError("");
        try {
            const response = await call({
                method: "POST",
                body: JSON.stringify({
                    reason: text,
                    items: selected.map((item) => ({ orderItemId: item.orderItemId, quantity: quantities[item.orderItemId] })),
                }),
            });
            if (!response.ok) {
                const body: Partial<ApiError> | null = await response.json().catch(() => null);
                throw new Error(body?.message || "İade talebi gönderilemedi. Lütfen tekrar deneyin.");
            }
            setOpen(false);
            setQuantities({});
            setReason("");
            setSuccess("İade talebiniz alındı. Sonucu bu sayfadan takip edebilirsiniz.");
            setData(await load());
        } catch (submitError) {
            setError((submitError as Error).message);
        } finally {
            sendingRef.current = false;
            setSending(false);
        }
    };

    return (
        <section className="order-returns" aria-label="İade">
            <h3 className="order-detail-title">İade</h3>
            {success && <p className="success-banner" role="status">{success}</p>}

            {data.requests.map((request) => (
                <div className="order-return-card" key={request.id}>
                    <div className="order-return-head">
                        <span className={`badge ${RETURN_STATUS_BADGE[request.status]}`}>{RETURN_STATUS_LABEL[request.status]}</span>
                        <span className="section-caption">{formatDate(request.createdAt)} · {money(request.amount)}</span>
                    </div>
                    <ul className="order-return-items">
                        {request.items.map((item) => <li key={item.orderItemId}>{item.productName} × {item.quantity}</li>)}
                    </ul>
                    <p className="section-caption">{STATUS_NOTE[request.status]}</p>
                    {request.adminNote && <p className="order-return-note"><b>Mağazanın notu:</b> {request.adminNote}</p>}
                </div>
            ))}

            {!data.canRequest && delivered && data.blockedReason && (
                <p className="section-caption">{data.blockedReason}</p>
            )}

            {data.canRequest && !open && (
                <div className="order-return-start">
                    {data.deadline && <p className="section-caption">Son iade talebi tarihi: {formatDate(data.deadline)}</p>}
                    <button type="button" className="button button-quiet" onClick={() => { setOpen(true); setSuccess(""); }}>
                        İade talebi oluştur
                    </button>
                </div>
            )}

            {data.canRequest && open && (
                <form className="order-return-form" aria-label="İade talebi formu" noValidate onSubmit={(event) => { void submit(event); }}>
                    <fieldset disabled={sending}>
                        <legend className="field-label">İade edilecek ürünler</legend>
                        {data.items.map((item) => (
                            <label className="order-return-row" key={item.orderItemId}>
                                <span>{item.productName} <span className="section-caption">({money(item.price)})</span></span>
                                {item.returnableQuantity > 0 ? (
                                    <select
                                        className="select"
                                        aria-label={`${item.productName} iade adedi`}
                                        value={quantities[item.orderItemId] ?? 0}
                                        onChange={(event) => setQuantities({ ...quantities, [item.orderItemId]: Number(event.target.value) })}
                                    >
                                        {Array.from({ length: item.returnableQuantity + 1 }, (_, n) => (
                                            <option key={n} value={n}>{n === 0 ? "İade etme" : `${n} adet`}</option>
                                        ))}
                                    </select>
                                ) : <span className="section-caption">Talep açılmış</span>}
                            </label>
                        ))}
                    </fieldset>
                    <label className="field">
                        <span className="field-label">İade sebebi</span>
                        <textarea className="textarea" value={reason} maxLength={RETURN_REASON_MAX} disabled={sending}
                                  placeholder="Örn. beden uymadı, ürün hasarlı geldi"
                                  onChange={(event) => setReason(event.target.value)} />
                    </label>
                    <p className="section-caption">İade tutarı: <b>{money(total)}</b>. Para iadesi, talebiniz onaylanınca mağaza tarafından yapılır.</p>
                    {error && <p className="error-banner" role="alert">{error}</p>}
                    <div className="order-return-actions">
                        <button type="submit" className="button button-primary" disabled={sending}>
                            {sending ? "Gönderiliyor..." : "Talebi gönder"}
                        </button>
                        <button type="button" className="button button-quiet" disabled={sending} onClick={() => { setOpen(false); setError(""); }}>
                            Vazgeç
                        </button>
                    </div>
                </form>
            )}
        </section>
    );
}
