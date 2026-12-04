import { useEffect, useState } from "react";
import { Link, useLocation, useNavigate, useParams, useSearchParams } from "react-router-dom";
import type { OrderResponse } from "../types/api";
import StoreHeader from "../components/StoreHeader";
import CustomerShipmentInfo from "../components/CustomerShipmentInfo";
import { clearRemoved } from "../cart";
import { guestFetch, rememberGuestOrder, tokenFromHash } from "../guestOrders";
import { CANCELLED, PAYMENT_PENDING } from "../orderStatus";
import { PAYMENT_REASON_KEY } from "./Checkout";
import { OrderDetails, Tracker } from "./MyOrders";

const money = (value: number | string | null | undefined): string => Number(value || 0).toLocaleString("tr-TR", { style: "currency", currency: "TRY" });
const formatDate = (value: string): string => new Date(value).toLocaleString("tr-TR", { dateStyle: "medium", timeStyle: "short" });

/**
 * Misafir siparişinin takip sayfası (/track/12#t=...). Sipariş yalnızca adresteki gizli anahtarla açılır;
 * anahtar # kısmında olduğu için sunucuya adres olarak gitmez, isteklerde başlıkla gönderilir.
 */
export default function GuestOrder() {
    const { id } = useParams();
    const navigate = useNavigate();
    const [searchParams] = useSearchParams();
    const paymentResult = searchParams.get("payment");
    const token = tokenFromHash(useLocation().hash);
    const [paymentReason] = useState(() => {
        try {
            const reason = sessionStorage.getItem(PAYMENT_REASON_KEY);
            sessionStorage.removeItem(PAYMENT_REASON_KEY);
            return paymentResult === "declined" ? reason : null;
        } catch {
            return null;
        }
    });
    const [order, setOrder] = useState<OrderResponse | null>(null);
    const [loading, setLoading] = useState(true);
    const [error, setError] = useState("");
    const [cancelling, setCancelling] = useState(false);
    const [showDetails, setShowDetails] = useState(false);
    const [copied, setCopied] = useState(false);

    const load = async (): Promise<OrderResponse> => {
        if (!token || !id) throw new Error("Sipariş bağlantısı geçersiz. Size verilen takip bağlantısının tamamını kullanın.");
        const response = await guestFetch(`/api/guest/orders/${encodeURIComponent(id)}`, token);
        if (response.status === 404) throw new Error("Sipariş bulunamadı. Bağlantının tamamını kopyaladığınızdan emin olun.");
        if (!response.ok) throw new Error("Sipariş yüklenemedi.");
        return response.json();
    };

    useEffect(() => {
        let active = true;
        load()
            .then((data) => {
                if (!active) return;
                setOrder(data);
                if (token) rememberGuestOrder(data.id, token);
            })
            .catch((loadError) => { if (active) setError((loadError as Error).message || "Sipariş yüklenemedi."); })
            .finally(() => { if (active) setLoading(false); });
        return () => { active = false; };
        // eslint-disable-next-line react-hooks/exhaustive-deps
    }, [id, token]);

    useEffect(() => {
        if (paymentResult === "success" || paymentResult === "review") clearRemoved();
    }, [paymentResult]);

    // Ödemesi işleniyorsa sonuç gelene kadar sayfa kendini yeniler.
    const processing = Boolean(order?.paymentProcessing);
    useEffect(() => {
        if (!processing) return undefined;
        const timer = window.setInterval(() => {
            load().then(setOrder).catch(() => { /* bir sonraki turda tekrar denenir */ });
        }, 5000);
        return () => window.clearInterval(timer);
        // eslint-disable-next-line react-hooks/exhaustive-deps
    }, [processing]);

    const cancelOrder = async () => {
        if (!order || !token) return;
        if (!window.confirm("Bu sipariş iptal edilsin mi? Ayrılan stok serbest bırakılır.")) return;
        setError("");
        setCancelling(true);
        try {
            const response = await guestFetch(`/api/guest/orders/${order.id}/cancel`, token, { method: "POST" });
            if (!response.ok) {
                const body = await response.json().catch(() => null);
                throw new Error(body?.message || "Sipariş iptal edilemedi.");
            }
            setOrder({ ...order, status: CANCELLED });
            // Adresin # kısmındaki anahtar korunur (sayfa yenilenince sipariş yine açılsın).
            void navigate({ search: "?payment=cancelled", hash: window.location.hash }, { replace: true });
        } catch (cancelError) {
            setError((cancelError as Error).message || "Sipariş iptal edilemedi.");
        } finally {
            setCancelling(false);
        }
    };

    const copyLink = async () => {
        try {
            await navigator.clipboard.writeText(`${window.location.origin}/track/${id}#t=${token}`);
            setCopied(true);
        } catch {
            setCopied(false);
        }
    };

    return (
        <div className="storefront">
            <StoreHeader />
            <main className="store-content">
                <h1 className="page-title">Sipariş takibi</h1>
                {paymentResult === "success" && <p className="success-banner" role="status">Ödemeniz onaylandı, siparişiniz hazırlanıyor.</p>}
                {paymentResult === "review" && <p className="error-banner" role="status">Ödemeniz alındı ve kontrol ediliyor.</p>}
                {paymentResult === "failed" && <p className="error-banner" role="status">Ödeme tamamlanmadı. Sipariş iptal edildi ve stok serbest bırakıldı.</p>}
                {paymentResult === "declined" && <p className="error-banner" role="status">{paymentReason ? `${paymentReason}. ` : ""}Ödeme tamamlanmadı, kartınızdan para çekilmedi. Siparişi aşağıdan tekrar ödeyebilir veya iptal edebilirsiniz.</p>}
                {paymentResult === "pending" && <p className="notice-banner" role="status">Ödemenizin sonucu henüz gelmedi. Bu sayfayı birkaç dakika sonra yenileyin.</p>}
                {paymentResult === "error" && <p className="error-banner" role="status">Ödeme sonucu doğrulanamadı. Siparişinizin durumunu aşağıdan kontrol edin; sorun sürerse bizimle iletişime geçin.</p>}
                {paymentResult === "cancelled" && <p className="success-banner" role="status">Sipariş iptal edildi, ayrılan stok serbest bırakıldı.</p>}
                {error && <p className="error-banner" role="alert">{error}</p>}

                {token && order && (
                    <section className="surface surface-pad" style={{ marginBottom: 16 }} data-testid="guest-tracking-link">
                        <h2 className="section-title">Sipariş numaranız: #{order.id}</h2>
                        <p className="section-caption">
                            Üye olmadan alışveriş yaptınız. Siparişinizi yalnızca bu sayfanın bağlantısıyla görebilirsiniz:
                            bağlantıyı kaydedin ve kimseyle paylaşmayın.
                        </p>
                        <div className="order-actions">
                            <button className="button button-quiet" type="button" onClick={() => void copyLink()}>
                                {copied ? "Bağlantı kopyalandı" : "Takip bağlantısını kopyala"}
                            </button>
                        </div>
                    </section>
                )}

                {loading ? (
                    <p className="section-caption">Yükleniyor...</p>
                ) : order ? (
                    <article className="surface surface-pad">
                        <div className="toolbar">
                            <div className="section-title">{formatDate(order.createdAt)}</div>
                            <div className="order-head-actions">
                                <b>{money(order.total)}</b>
                                <button className="button button-quiet" type="button" aria-expanded={showDetails}
                                    onClick={() => setShowDetails((open) => !open)}>
                                    {showDetails ? "Detayları gizle" : "Sipariş detayları"}
                                </button>
                            </div>
                        </div>
                        <Tracker status={order.status} processing={order.paymentProcessing} />
                        <CustomerShipmentInfo shipment={order.shipment} />
                        <div style={{ marginTop: 12 }}>
                            {order.items.map((item) => (
                                <div key={item.productId} className="order-line">
                                    <Link to={`/product/${item.productId}`}>{item.productName}</Link>
                                    <span>{item.quantity} × {money(item.price)}</span>
                                </div>
                            ))}
                        </div>
                        <div className="section-caption" style={{ marginTop: 10 }}>
                            Teslimat: {order.firstName} {order.lastName}, {order.neighborhood} Mah. {order.address}, {order.district}/{order.city}
                        </div>
                        {showDetails && token && <OrderDetails orderId={order.id} guestToken={token} />}
                        {order.status === PAYMENT_PENDING && !order.paymentProcessing && token && (
                            <div className="order-actions">
                                <button className="button button-primary" type="button" disabled={cancelling}
                                    onClick={() => navigate(`/checkout?order=${order.id}#t=${token}`)}>
                                    Ödemeyi yap
                                </button>
                                <button className="button button-danger" type="button" disabled={cancelling}
                                    onClick={() => void cancelOrder()}>
                                    {cancelling ? "İptal ediliyor..." : "Siparişi iptal et"}
                                </button>
                            </div>
                        )}
                    </article>
                ) : (
                    <div className="surface empty-state">
                        <Link className="button button-primary" to="/home">Alışverişe dön</Link>
                    </div>
                )}
            </main>
        </div>
    );
}
