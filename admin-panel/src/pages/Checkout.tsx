import { useEffect, useRef, useState, type FormEvent, type SyntheticEvent } from "react";
import { Link, useNavigate, useSearchParams } from "react-router-dom";
import { PAYMENT_PENDING } from "../orderStatus";
import { apiFetch } from "../api";
import { clearCart, getCart, syncCart, type CartItem } from "../cart";
import { guestFetch, rememberGuestOrder, tokenFromHash, trackPath } from "../guestOrders";
import { isLoggedIn } from "../session";
import type {
    ApiError, CheckoutCard, CheckoutRequest, CheckoutResponse, GuestCheckoutResponse, OrderResponse, PayOrderRequest,
    PaymentStatusResponse, ProfileResponse,
} from "../types/api";
import StoreHeader from "../components/StoreHeader";
import useLiveCart from "../useLiveCart";
import usePaymentAvailability from "../usePaymentAvailability";
import { CartNotice } from "./Cart";

const money = (value: number | string | null | undefined): string => Number(value || 0).toLocaleString("tr-TR", { style: "currency", currency: "TRY" });
const ADDRESS_API = "https://api.turkiyeapi.dev/v1";
/** İl, ilçe veya mahalle (adres API'sinden). */
interface Place {
    id: number;
    name: string;
}
const loadList = (path: string): Promise<Place[]> => fetch(`${ADDRESS_API}/${path}`)
    .then((response) => response.json())
    .then((body: { data?: Place[] }) => (body.data ?? []).map(({ id, name }) => ({ id, name })).sort((a, b) => a.name.localeCompare(b.name, "tr")));
const digits = (value: string): string => value.replace(/\D/g, "");
/** ad@alan.uzantı biçimi: boşluksuz, tek @, alan adında baştan ve sondan uzak bir nokta. */
const looksLikeEmail = (value: string): boolean => {
    const at = value.indexOf("@");
    if (at <= 0 || at !== value.lastIndexOf("@") || /\s/.test(value)) return false;
    const domain = value.slice(at + 1);
    const dot = domain.lastIndexOf(".");
    return dot > 0 && dot < domain.length - 1;
};

const blankCard: CheckoutCard = { holderName: "", number: "", expireMonth: "", expireYear: "", cvc: "" };
const currentYear = new Date().getFullYear();
const expireYears = Array.from({ length: 16 }, (_, index) => String(currentYear + index));
const expireMonths = Array.from({ length: 12 }, (_, index) => String(index + 1).padStart(2, "0"));
const groupCardNumber = (value: string): string => digits(value).slice(0, 19).replace(/(\d{4})(?=\d)/g, "$1 ");
const luhnValid = (number: string): boolean => {
    let sum = 0;
    for (let index = 0; index < number.length; index += 1) {
        let digit = Number(number[number.length - 1 - index]);
        if (index % 2 === 1) { digit *= 2; if (digit > 9) digit -= 9; }
        sum += digit;
    }
    return number.length >= 15 && sum % 10 === 0;
};
export const PAYMENT_REASON_KEY = "payment-reason";
const GUEST_KEY = "guest-checkout-key";
const readGuestKey = (): string | null => {
    try {
        const value = sessionStorage.getItem(GUEST_KEY);
        return value && /^[A-Za-z0-9-]{8,64}$/.test(value) ? value : null;
    } catch {
        return null;
    }
};
const storeGuestKey = (key: string): string => {
    try { sessionStorage.setItem(GUEST_KEY, key); } catch { /* gizli sekme vb.: yalnız bellekte kalır */ }
    return key;
};
// Ödeme genelde 0,5 sn içinde biter: ilk soru erken, sonrakiler saniyede bir.
// Sunucu cevabı sonuç gelene kadar bekletir (en fazla PROCESSING_WAIT_MS); sonuç gelir gelmez döner.
const PROCESSING_WAIT_MS = 10000;
const PROCESSING_RETRY_MS = 1000; // bağlantı hatasında tekrar sormadan önce
const PROCESSING_GIVE_UP_MS = 90000; // ~90 sn; sonrasında Siparişlerim'e yönlendirilir
const PAYMENT_RESULTS: readonly string[] = ["success", "failed", "review", "pending", "declined", "error"];

/** Teslimat ve fatura bilgileri formu. */
interface CheckoutForm {
    firstName: string;
    lastName: string;
    phone: string;
    email: string;
    identityNumber: string;
    city: string;
    district: string;
    neighborhood: string;
    address: string;
}

const blankForm: CheckoutForm = {
    firstName: "", lastName: "", phone: "", email: "", identityNumber: "",
    city: "", district: "", neighborhood: "", address: "",
};

/** Ödeme ekranındaki satır: sepetten ya da ödenecek mevcut siparişten. */
type CheckoutItem = Pick<CartItem, "id" | "name" | "price" | "quantity"> & { stock?: number | null; imageUrl?: string | null };

export default function Checkout() {
    const navigate = useNavigate();
    const [searchParams] = useSearchParams();
    const payOrderId = searchParams.get("order");
    // Misafir (hesapsız) alışveriş: sipariş /api/guest uçlarıyla açılır. Var olan misafir siparişini
    // ödemede takip anahtarı adresin # kısmından gelir (/checkout?order=12#t=...).
    const [guest] = useState(() => !isLoggedIn());
    const [guestToken, setGuestToken] = useState<string | null>(() => tokenFromHash(window.location.hash));
    /** Ödeme bitince (ya da sonucu belirsizken) gidilecek sayfa: girişlide Siparişlerim, misafirde takip sayfası. */
    const resultPath = (outcome: string, orderId: number | string | null = payOrderId, token = guestToken): string =>
        guest && orderId && token ? trackPath(orderId, token, outcome) : `/orders?payment=${encodeURIComponent(outcome)}`;
    const [payOrder, setPayOrder] = useState<OrderResponse | null>(null);
    const [items, setItems] = useState<CheckoutItem[]>(() => (payOrderId ? [] : getCart()));
    const [stockLoading, setStockLoading] = useState(true);
    const [stockError, setStockError] = useState("");
    const [form, setForm] = useState<CheckoutForm>(blankForm);
    const [error, setError] = useState("");
    const [saving, setSaving] = useState(false);
    const [threeDSHtml, setThreeDSHtml] = useState("");
    // 2D ödeme kabul edildi, sonucu bekleniyor: bu siparişin durumunu soruyoruz.
    const [processingOrderId, setProcessingOrderId] = useState<number | null>(null);
    const [card, setCard] = useState<CheckoutCard>(blankCard);
    const threeDSFrame = useRef<HTMLIFrameElement>(null);
    // Her ödeme denemesinin anahtarı. Cevap gelmeden bağlantı koparsa tekrar gönderimde aynı anahtar
    // gider; sunucu bunu aynı deneme sayar ve kartı ikinci kez çekmez. Cevap gelince yeni anahtar üretilir.
    // Misafirde yeni sipariş isteğinin anahtarı bu sekmede de saklanır: cevap gelmeden bağlantı koptuysa ya da
    // sayfa yenilendiyse tekrar gönderimde aynı anahtar gider ve sunucu yeni sipariş açmak yerine aynı siparişi
    // (yeni takip anahtarıyla) döndürür. Anahtar yalnız kesin bir cevap gelince yenilenir.
    const guestCheckoutKey = guest && !payOrderId;
    const paymentKey = useRef(guestCheckoutKey ? (readGuestKey() ?? storeGuestKey(crypto.randomUUID())) : crypto.randomUUID());
    // Ödeme sürerken sepet yenilenmez; diğer zamanlarda başka biri ürünü bitirirse anında görülür.
    const [cartNotice, clearCartNotice] = useLiveCart(!payOrderId && !saving && !threeDSHtml && !processingOrderId);
    const [forceThreeDS, setForceThreeDS] = useState(false);
    const [provinces, setProvinces] = useState<Place[]>([]);
    const [districts, setDistricts] = useState<Place[]>([]);
    const [neighborhoods, setNeighborhoods] = useState<Place[]>([]);
    const [provinceId, setProvinceId] = useState("");
    const [districtId, setDistrictId] = useState("");
    const [addressLoadFailed, setAddressLoadFailed] = useState(false);
    const [profileAddress, setProfileAddress] = useState<ProfileResponse | null>(null);
    // 3D Secure çerçevesi açıkken hangi siparişin ödendiği (misafirde sonuç takip sayfasında gösterilir).
    const [threeDSOrderId, setThreeDSOrderId] = useState<number | string | null>(payOrderId);
    // Olay dinleyicileri her zaman güncel sipariş/anahtarla yönlendirsin diye.
    const resultPathRef = useRef((outcome: string, orderId?: number | string | null) => resultPath(outcome, orderId));
    useEffect(() => {
        resultPathRef.current = (outcome, orderId) => resultPath(outcome, orderId ?? threeDSOrderId);
    });

    useEffect(() => {
        if (!payOrderId) return undefined;
        let active = true;
        const load = async (): Promise<OrderResponse | undefined> => {
            if (!guest) {
                const response = await apiFetch("/api/orders");
                if (!response.ok) throw new Error("Sipariş yüklenemedi.");
                return ((await response.json()) as OrderResponse[]).find((item) => String(item.id) === payOrderId);
            }
            if (!guestToken) throw new Error("Sipariş bağlantısı geçersiz. Size verilen takip bağlantısını kullanın.");
            const response = await guestFetch(`/api/guest/orders/${encodeURIComponent(payOrderId)}`, guestToken);
            if (response.status === 404) return undefined;
            if (!response.ok) throw new Error("Sipariş yüklenemedi.");
            return response.json();
        };
        load()
            .then((order) => {
                if (!order) throw new Error("Sipariş bulunamadı.");
                if (order.status !== PAYMENT_PENDING) throw new Error("Bu siparişin ödemesi artık beklemede değil.");
                if (!active) return;
                setPayOrder(order);
                setItems(order.items.map((item) => ({
                    id: item.productId, name: item.productName, price: item.price,
                    quantity: item.quantity, stock: item.quantity,
                })));
            })
            .catch((loadError) => { if (active) setStockError(loadError.message || "Sipariş yüklenemedi."); })
            .finally(() => { if (active) setStockLoading(false); });
        return () => { active = false; };
    }, [payOrderId, guest, guestToken]);

    useEffect(() => {
        if (payOrderId) return undefined;
        let active = true;
        const refresh = () => setItems(getCart());
        window.addEventListener("cart-changed", refresh);
        syncCart()
            .catch((loadError) => { if (active) setStockError(loadError.message || "Sepet stokları kontrol edilemedi."); })
            .finally(() => { if (active) setStockLoading(false); });
        return () => { active = false; window.removeEventListener("cart-changed", refresh); };
    }, [payOrderId]);

    useEffect(() => {
        loadList("provinces?fields=id,name&limit=100").then(setProvinces).catch(() => setAddressLoadFailed(true));
    }, []);

    useEffect(() => {
        if (guest) return undefined; // misafirin profili yok; bilgileri formda kendisi girer
        let active = true;
        apiFetch("/api/profile")
            .then(async (response) => {
                if (!response.ok) throw new Error("Profil bilgileri yüklenemedi.");
                const profile: ProfileResponse = await response.json();
                if (!active) return;
                setForm((current) => ({
                    ...current,
                    firstName: profile.firstName || current.firstName,
                    lastName: profile.lastName || current.lastName,
                    phone: profile.phone || current.phone,
                    email: profile.email || current.email,
                    identityNumber: profile.identityNumber || current.identityNumber,
                    city: profile.city || current.city,
                    district: profile.district || current.district,
                    neighborhood: profile.neighborhood || current.neighborhood,
                    address: profile.address || current.address,
                }));
                setProfileAddress(profile);
            })
            .catch((loadError) => { if (active) setError(loadError.message || "Profil bilgileri yüklenemedi."); });
        return () => { active = false; };
    }, [guest]);

    useEffect(() => {
        if (!profileAddress?.city || provinces.length === 0) return undefined;
        let active = true;
        const province = provinces.find((item) => item.name === profileAddress.city);
        if (!province) return undefined;

        const loadSavedAddress = async () => {
            setProvinceId(String(province.id));
            try {
                const nextDistricts = await loadList(`districts?provinceId=${province.id}&fields=id,name&limit=100`);
                if (!active) return;
                setDistricts(nextDistricts);
                const district = nextDistricts.find((item) => item.name === profileAddress.district);
                if (!district) return;
                setDistrictId(String(district.id));
                const nextNeighborhoods = await loadList(`neighborhoods?districtId=${district.id}&fields=id,name&limit=1000`);
                if (active) setNeighborhoods(nextNeighborhoods);
            } catch {
                if (active) setAddressLoadFailed(true);
            }
        };
        void loadSavedAddress();
        return () => { active = false; };
    }, [profileAddress, provinces]);

    const pickProvince = (id: string) => {
        const province = provinces.find((item) => String(item.id) === id);
        setProvinceId(id);
        setDistrictId("");
        setDistricts([]);
        setNeighborhoods([]);
        setForm((current) => ({ ...current, city: province?.name ?? "", district: "", neighborhood: "" }));
        if (id) loadList(`districts?provinceId=${id}&fields=id,name&limit=100`).then(setDistricts).catch(() => setAddressLoadFailed(true));
    };

    const pickDistrict = (id: string) => {
        const district = districts.find((item) => String(item.id) === id);
        setDistrictId(id);
        setNeighborhoods([]);
        setForm((current) => ({ ...current, district: district?.name ?? "", neighborhood: "" }));
        if (id) loadList(`neighborhoods?districtId=${id}&fields=id,name&limit=1000`).then(setNeighborhoods).catch(() => setAddressLoadFailed(true));
    };

    const total = items.reduce((sum, item) => sum + Number(item.price) * item.quantity, 0);
    const unavailable = items.filter((item) => item.quantity > Number(item.stock ?? 0));
    const lettersOnly = (value: string): string => value.replace(/[^\p{L}\s'.-]/gu, "");
    const phoneChars = (value: string): string => {
        const raw = digits(value).slice(0, 11);
        return [raw.slice(0, 4), raw.slice(4, 7), raw.slice(7, 9), raw.slice(9, 11)].filter(Boolean).join(" ");
    };
    const update = (field: keyof CheckoutForm, value: string) => setForm((current) => ({ ...current, [field]: value }));

    const updateCard = (field: keyof CheckoutCard, value: string) => setCard((current) => ({ ...current, [field]: value }));

    const cardError = () => {
        const number = digits(card.number);
        if (!card.holderName.trim()) return "Kart üzerindeki ismi girin.";
        if (!luhnValid(number)) return "Kart numarası geçersiz.";
        if (!card.expireMonth || !card.expireYear) return "Son kullanma tarihini seçin.";
        const now = new Date();
        if (Number(card.expireYear) === now.getFullYear() && Number(card.expireMonth) < now.getMonth() + 1) return "Kartın son kullanma tarihi geçmiş.";
        if (!/^\d{3,4}$/.test(card.cvc)) return "CVC 3 veya 4 haneli olmalı.";
        return "";
    };

    const submit = async (event: FormEvent<HTMLFormElement>) => {
        event.preventDefault();
        if (saving || threeDSHtml || processingOrderId) return;
        setError("");
        if (stockLoading || stockError) return setError(stockError || "Sepet stokları doğrulanamadı. Lütfen tekrar deneyin.");
        if (unavailable.length) return setError("Sepetinizde yeterli stoğu olmayan ürünler var. Sipariş vermek için sepetinizi düzenleyin.");
        if (!payOrderId) {
            if (!form.firstName.trim() || !form.lastName.trim()) return setError("Ad ve soyad zorunlu.");
            // Boşluk, tire ve parantezler atılınca geriye 05xxxxxxxxx, 5xxxxxxxxx veya +905xxxxxxxxx kalmalı.
            if (!/^(?:\+90|0)?5\d{9}$/.test(form.phone.replace(/[\s()-]/g, ""))) return setError("Geçerli bir telefon numarası girin (05xx xxx xx xx).");
        }
        if (!looksLikeEmail(form.email.trim())) return setError("Geçerli bir e-posta adresi girin.");
        if (!/^\d{11}$/.test(form.identityNumber)) return setError("T.C. kimlik numarası 11 haneli olmalı.");
        if (!payOrderId && (!form.city || !form.district || !form.neighborhood || !form.address.trim())) return setError("İl, ilçe, mahalle ve açık adres zorunlu.");
        const invalidCard = cardError();
        if (invalidCard) return setError(invalidCard);

        const cardBody = {
            holderName: card.holderName.trim(),
            number: digits(card.number),
            expireMonth: card.expireMonth,
            expireYear: card.expireYear,
            cvc: card.cvc,
        };
        const body: PayOrderRequest | CheckoutRequest = payOrderId
            ? { email: form.email.trim(), identityNumber: form.identityNumber, forceThreeDS, card: cardBody }
            : {
                firstName: form.firstName.trim(),
                lastName: form.lastName.trim(),
                phone: form.phone.trim(),
                email: form.email.trim(),
                identityNumber: form.identityNumber,
                forceThreeDS,
                city: form.city.trim(),
                district: form.district.trim(),
                neighborhood: form.neighborhood,
                address: form.address.trim(),
                items: items.map((item) => ({ productId: item.id, quantity: item.quantity })),
                card: cardBody,
            };

        setSaving(true);
        try {
            let response;
            const path = guest
                ? (payOrderId ? `/api/guest/orders/${encodeURIComponent(payOrderId)}/pay` : "/api/guest/checkout")
                : (payOrderId ? `/api/payments/orders/${encodeURIComponent(payOrderId)}/pay` : "/api/payments/checkout");
            const request: RequestInit = {
                method: "POST",
                headers: { "Idempotency-Key": paymentKey.current },
                body: JSON.stringify(body),
            };
            try {
                response = guest && payOrderId && guestToken ? await guestFetch(path, guestToken, request) : await apiFetch(path, request);
            } catch {
                // Cevap gelmedi: ödeme alınmış olabilir. Anahtar aynı kalır, tekrar denemek güvenli.
                throw new Error(guest
                    ? "Bağlantı kesildi. Aynı bilgilerle tekrar deneyin: siparişiniz açıldıysa aynı sipariş gösterilir, kartınızdan iki kez çekilmez."
                    : "Bağlantı kesildi. Siparişlerim sayfasını kontrol edin veya aynı bilgilerle tekrar deneyin.");
            }
            // 5xx: işlem sonucu belirsiz olabilir; misafirde anahtar korunur (tekrar deneme aynı siparişi bulur).
            if (!guestCheckoutKey) paymentKey.current = crypto.randomUUID();
            else if (response.status < 500) paymentKey.current = storeGuestKey(crypto.randomUUID());
            const raw: ((CheckoutResponse | GuestCheckoutResponse) & Partial<ApiError>) | null = await response.json().catch(() => null);
            if (!response.ok) throw new Error(raw?.message || "Ödeme alınamadı.");
            let result = raw as CheckoutResponse | null;
            let orderId: number | string | null = payOrderId;
            let token = guestToken;
            if (guest && !payOrderId && raw && "trackingToken" in raw) {
                // Yeni misafir siparişi: anahtar yalnız bu cevapta gelir. Hatırla, sepeti boşalt (ürünler siparişte ayrıldı).
                result = raw.payment;
                orderId = raw.orderId;
                token = raw.trackingToken;
                rememberGuestOrder(raw.orderId, raw.trackingToken);
                setGuestToken(raw.trackingToken);
                clearCart();
            }
            setCard((current) => ({ ...current, number: "", cvc: "" }));
            if (result?.result === "processing" && (result.orderId ?? orderId)) {
                setProcessingOrderId(Number(result.orderId ?? orderId));
                setSaving(false);
                return;
            }
            if (result?.result === "threeds" && result.threeDSHtmlContent) {
                setThreeDSOrderId(orderId);
                setThreeDSHtml(result.threeDSHtmlContent);
                setSaving(false);
                return;
            }
            const outcome = result && PAYMENT_RESULTS.includes(result.result) ? result.result : "pending";
            void navigate(resultPath(outcome, orderId, token), { replace: true });
        } catch (saveError) {
            setSaving(false);
            setError((saveError as Error).message || "Ödeme alınamadı.");
        }
    };

    // 3D Secure bitince iyzico, backend'deki dönüş sayfasını (ör. ngrok adresi) iframe'de açar.
    // O sayfa sonucu postMessage ile bildirir; yalnızca kendi iframe'imizden gelen mesajı kabul ederiz.
    useEffect(() => {
        if (!threeDSHtml) return undefined;
        const onMessage = (event: MessageEvent) => {
            if (!threeDSFrame.current || event.source !== threeDSFrame.current.contentWindow) return;
            const data = event.data;
            // Çerçeve hazır: bankanın 3D sayfasını ona gönder (srcdoc yerine; bkz. public/threeds-frame.js).
            if (data?.type === "threeds-frame-ready" && event.origin === window.location.origin) {
                (event.source as Window).postMessage({ type: "threeds-html", html: threeDSHtml }, window.location.origin);
                return;
            }
            if (data?.type !== "iyzico-payment-result" || !PAYMENT_RESULTS.includes(data.result)) return;
            void navigate(resultPathRef.current(data.result), { replace: true });
        };
        window.addEventListener("message", onMessage);
        return () => window.removeEventListener("message", onMessage);
    }, [threeDSHtml, navigate]);

    const handlePaymentFrameLoad = (event: SyntheticEvent<HTMLIFrameElement>) => {
        const frameWindow = event.currentTarget.contentWindow;
        if (!frameWindow) return;
        try {
            const location = frameWindow.location;
            if (location.origin !== window.location.origin || location.pathname !== "/orders") return;
            const result = new URLSearchParams(location.search).get("payment");
            if (result && PAYMENT_RESULTS.includes(result)) {
                void navigate(resultPathRef.current(result), { replace: true });
            }
        } catch (loadError) {
            if ((loadError as Error).name !== "SecurityError") throw loadError;
        }
    };

    const header = (
        <StoreHeader syncCartOnMount={false} />
    );
    // "Ödemeniz işleniyor…": sunucuya bir kez sorar, sunucu sonucu gelene kadar bekletip hemen
    // cevaplar (genelde 1 sn'den kısa). Bekleme süresi dolarsa veya bağlantı koparsa tekrar sorar.
    useEffect(() => {
        if (!processingOrderId) return undefined;
        let active = true;
        let timer: ReturnType<typeof setTimeout> | undefined;
        const controller = new AbortController();
        const giveUpAt = Date.now() + PROCESSING_GIVE_UP_MS;
        const check = async () => {
            let retryAfter = 0;
            try {
                const response = guest && guestToken
                    ? await guestFetch(`/api/guest/orders/${encodeURIComponent(processingOrderId)}/status?waitMs=${PROCESSING_WAIT_MS}`,
                        guestToken, { signal: controller.signal })
                    : await apiFetch(`/api/payments/orders/${encodeURIComponent(processingOrderId)}/status?waitMs=${PROCESSING_WAIT_MS}`,
                        { signal: controller.signal });
                const status: PaymentStatusResponse | null = response.ok ? await response.json() : null;
                if (!active) return;
                // "processing": sunucu zaten bekletti, hemen tekrar sor. Başka bir ara durum ya da
                // hata: sunucuyu boşuna meşgul etmemek için biraz bekle.
                if (status?.result !== "processing") retryAfter = PROCESSING_RETRY_MS;
                if (status && ["success", "review", "declined", "failed"].includes(status.result)) {
                    // Sebep adrese yazılmaz (sahte linkle sahte mesaj gösterilemesin); bu sekmenin hafızasında taşınır.
                    try {
                        if (status.message) sessionStorage.setItem(PAYMENT_REASON_KEY, status.message);
                        else sessionStorage.removeItem(PAYMENT_REASON_KEY);
                    } catch { /* gizli sekme vb.: sebepsiz devam */ }
                    void navigate(resultPathRef.current(status.result, processingOrderId), { replace: true });
                    return;
                }
            } catch {
                // Bağlantı anlık koptuysa biraz bekleyip tekrar sorarız.
                retryAfter = PROCESSING_RETRY_MS;
            }
            if (!active) return;
            if (Date.now() >= giveUpAt) {
                void navigate(resultPathRef.current("pending", processingOrderId), { replace: true });
                return;
            }
            timer = setTimeout(check, retryAfter);
        };
        void check();
        return () => { active = false; controller.abort(); clearTimeout(timer); };
    }, [processingOrderId, navigate, guest, guestToken]);

    const locked = saving || Boolean(threeDSHtml) || Boolean(processingOrderId);
    // RabbitMQ kapalıyken 3D Secure'suz ödeme alınmaz; 3D Secure doğrudan çalıştığı için o seçilebilir.
    const twoDAvailable = usePaymentAvailability(!threeDSHtml && !processingOrderId);
    const twoDBlocked = !twoDAvailable && !forceThreeDS;

    if (!payOrderId && items.length === 0) {
        return (
            <div className="storefront">
                {header}
                <main className="store-content">
                    <div className="surface empty-state">
                        <h3>Sepetiniz boş</h3>
                        <Link className="button button-primary" to="/home">Alışverişe başla</Link>
                    </div>
                </main>
            </div>
        );
    }

    const contactFields = (
        <>
            <label className="field">
                <span className="field-label">E-posta</span>
                <input className="input" required type="email" maxLength={254} autoComplete="email" value={form.email} onChange={(event) => update("email", event.target.value)} />
            </label>
            <label className="field">
                <span className="field-label">T.C. kimlik numarası</span>
                <input className="input" required inputMode="numeric" autoComplete="off" maxLength={11} value={form.identityNumber} onChange={(event) => update("identityNumber", digits(event.target.value).slice(0, 11))} />
            </label>
        </>
    );

    return (
        <div className="storefront">
            {header}
            <main className="store-content">
                <h1 className="page-title">{payOrderId ? "Siparişi öde" : "Satın al"}</h1>
                {cartNotice && <CartNotice text={cartNotice} onClose={clearCartNotice} />}
                <form className="checkout-layout" noValidate onSubmit={submit}>
                    <div className="checkout-forms">
                        <section className="surface surface-pad">
                            <h2 className="section-title">Teslimat bilgileri</h2>
                            {payOrderId ? (
                                <fieldset className="checkout-delivery-fields" disabled={locked}>
                                    {payOrder && (
                                        <p className="section-caption">
                                            {payOrder.firstName} {payOrder.lastName}, {payOrder.phone}<br />
                                            {payOrder.neighborhood} Mah. {payOrder.address}, {payOrder.district}/{payOrder.city}
                                        </p>
                                    )}
                                    <div className="form-grid">{contactFields}</div>
                                </fieldset>
                            ) : (
                            <fieldset className="checkout-delivery-fields" disabled={locked}>
                            <div className="form-grid">
                                <label className="field">
                                    <span className="field-label">Ad</span>
                                    <input className="input" required maxLength={60} autoComplete="given-name" value={form.firstName} onChange={(event) => update("firstName", lettersOnly(event.target.value))} />
                                </label>
                                <label className="field">
                                    <span className="field-label">Soyad</span>
                                    <input className="input" required maxLength={60} autoComplete="family-name" value={form.lastName} onChange={(event) => update("lastName", lettersOnly(event.target.value))} />
                                </label>
                                <label className="field span-2">
                                    <span className="field-label">Telefon</span>
                                    <input className="input" required type="tel" maxLength={14} autoComplete="tel" placeholder="05xx xxx xx xx" value={form.phone} onChange={(event) => update("phone", phoneChars(event.target.value))} />
                                </label>
                                {contactFields}
                                <label className="field">
                                    <span className="field-label">İl</span>
                                    <select className="input" required value={provinceId} onChange={(event) => pickProvince(event.target.value)}>
                                        <option value="">İl seçin</option>
                                        {provinces.map((item) => <option key={item.id} value={item.id}>{item.name}</option>)}
                                    </select>
                                </label>
                                <label className="field">
                                    <span className="field-label">İlçe</span>
                                    <select className="input" required value={districtId} disabled={!provinceId} onChange={(event) => pickDistrict(event.target.value)}>
                                        <option value="">{provinceId ? "İlçe seçin" : "Önce il seçin"}</option>
                                        {districts.map((item) => <option key={item.id} value={item.id}>{item.name}</option>)}
                                    </select>
                                </label>
                                <label className="field span-2">
                                    <span className="field-label">Mahalle</span>
                                    <select className="input" required value={form.neighborhood} disabled={!districtId} onChange={(event) => update("neighborhood", event.target.value)}>
                                        <option value="">{districtId ? "Mahalle seçin" : "Önce ilçe seçin"}</option>
                                        {neighborhoods.map((item) => <option key={item.id} value={item.name}>{item.name}</option>)}
                                    </select>
                                </label>
                                {addressLoadFailed && <p className="error-banner span-2" role="alert">Adres listesi yüklenemedi. İnternet bağlantınızı kontrol edip sayfayı yenileyin.</p>}
                                <label className="field span-2">
                                    <span className="field-label">Açık adres</span>
                                    <textarea className="input" required rows={3} maxLength={300} autoComplete="street-address" value={form.address} onChange={(event) => update("address", event.target.value)} />
                                </label>
                            </div>
                            </fieldset>
                            )}
                        </section>

                        <section className="surface surface-pad">
                            <h2 className="section-title">Kart bilgileri</h2>
                            <p className="page-subtitle">Kart bilgileriniz yalnızca ödeme için iyzico'ya iletilir; bu sitede saklanmaz.</p>
                            {processingOrderId ? (
                                <div className="processing-box" role="status" aria-live="polite">
                                    <span className="spinner" aria-hidden="true" />
                                    <div>
                                        <strong>Ödemeniz işleniyor…</strong>
                                        <p>Bankanızdan onay bekleniyor, bu genelde birkaç saniye sürer. Lütfen sayfayı kapatmayın.</p>
                                    </div>
                                </div>
                            ) : threeDSHtml ? (
                                <>
                                    <p className="section-caption">Bankanızın 3D Secure doğrulamasını tamamlayın.</p>
                                    <iframe ref={threeDSFrame} className="checkout-payment-frame" title="3D Secure doğrulama"
                                        src="/threeds-frame.html" onLoad={handlePaymentFrameLoad} />
                                </>
                            ) : (
                                <fieldset className="checkout-card-fields" disabled={locked}>
                                    <div className="form-grid">
                                        <label className="field span-2">
                                            <span className="field-label">Kart üzerindeki isim</span>
                                            <input className="input" required maxLength={100} autoComplete="cc-name" value={card.holderName} onChange={(event) => updateCard("holderName", lettersOnly(event.target.value))} />
                                        </label>
                                        <label className="field span-2">
                                            <span className="field-label">Kart numarası</span>
                                            <input className="input" required inputMode="numeric" autoComplete="cc-number" placeholder="0000 0000 0000 0000" maxLength={23} value={card.number} onChange={(event) => updateCard("number", groupCardNumber(event.target.value))} />
                                        </label>
                                        <div className="field">
                                            <span className="field-label">Son kullanma tarihi</span>
                                            <div className="checkout-expiry">
                                                <select className="input" required aria-label="Ay" autoComplete="cc-exp-month" value={card.expireMonth} onChange={(event) => updateCard("expireMonth", event.target.value)}>
                                                    <option value="">Ay</option>
                                                    {expireMonths.map((month) => <option key={month} value={month}>{month}</option>)}
                                                </select>
                                                <select className="input" required aria-label="Yıl" autoComplete="cc-exp-year" value={card.expireYear} onChange={(event) => updateCard("expireYear", event.target.value)}>
                                                    <option value="">Yıl</option>
                                                    {expireYears.map((year) => <option key={year} value={year}>{year}</option>)}
                                                </select>
                                            </div>
                                        </div>
                                        <label className="field">
                                            <span className="field-label">CVC</span>
                                            <input className="input" required inputMode="numeric" autoComplete="cc-csc" maxLength={4} value={card.cvc} onChange={(event) => updateCard("cvc", digits(event.target.value).slice(0, 4))} />
                                        </label>
                                    </div>
                                </fieldset>
                            )}
                        </section>
                    </div>

                    <aside className="surface surface-pad checkout-summary">
                        <h2 className="section-title">Sipariş özeti</h2>
                        {items.map((item) => (
                            <div className="checkout-line" key={item.id}>
                                <span>{item.name} × {item.quantity}</span>
                                <b>{money(Number(item.price) * item.quantity)}</b>
                            </div>
                        ))}
                        <div className="checkout-line checkout-total"><span>Toplam</span><b>{money(total)}</b></div>
                        {stockLoading && <p>{payOrderId ? "Sipariş yükleniyor…" : "Stoklar kontrol ediliyor…"}</p>}
                        {stockError && <p className="error-banner" role="alert">{stockError}</p>}
                        {!stockLoading && unavailable.length > 0 && <p className="error-banner" role="alert">Yeterli stok yok: {unavailable.map((item) => item.name).join(", ")}. <Link to="/cart">Sepeti düzenle</Link></p>}
                        <button
                            className={`button ${forceThreeDS ? "button-primary" : "button-quiet"}`}
                            type="button"
                            disabled={locked}
                            aria-pressed={forceThreeDS}
                            onClick={() => setForceThreeDS((enabled) => !enabled)}
                        >
                            3D Secure: {forceThreeDS ? "Açık" : "Kapalı"}
                        </button>
                        <p className="section-caption">Açıkken bankanızın doğrulama ekranı bu sayfada açılır.</p>
                        {!twoDAvailable && (
                            <p className="notice-banner" role="status" data-testid="payment-unavailable">
                                Ödeme sistemimizde geçici bir sorun var: 3D Secure olmadan şu an ödeme alınamıyor.
                                3D Secure'u açarak ödeyebilir ya da birkaç dakika sonra tekrar deneyebilirsiniz.
                            </p>
                        )}
                        {error && <p className="error-banner" role="alert">{error}</p>}
                        <button className="button button-primary" type="submit" disabled={locked || twoDBlocked || stockLoading || Boolean(stockError) || unavailable.length > 0}>
                            {saving ? "Ödeme alınıyor..." : processingOrderId ? "Ödemeniz işleniyor…" : threeDSHtml ? "Banka doğrulaması bekleniyor" : `${money(total)} öde`}
                        </button>
                    </aside>
                </form>
            </main>
        </div>
    );
}
