import { useCallback, useEffect, useState } from "react";
import { useLocation } from "react-router-dom";
import { type ReviewAiPower, type ReviewAiState, fetchReviewAiPower, setReviewAiPower } from "../adminReviewAi";
import "../reviews.css";

const TITLES: Record<Exclude<ReviewAiState, "DISABLED">, string> = {
    STARTING: "Açılıyor…", ON: "Açık", ERROR: "Hata", NO_RESPONSE: "Servis yanıt vermiyor",
};
const NOTES: Partial<Record<ReviewAiState, string>> = {
    STARTING: "Küfür, çelişki, konu, ürün türü ve soru kontrolü servis açılınca başlar; bekleyenler sırayla incelenir.",
    ERROR: "Yapay zekâ başlatılamadı ya da durdu. Bir dakika içinde kendiliğinden yeniden denenir.",
    NO_RESPONSE: "Yapay zekâ servisi çalışmıyor olabilir. Siteyi baslat.ps1 ile yeniden başlatın.",
};
const SLOW_MS = 10_000;
/** Servis açılırken durum daha sık sorulur. */
const FAST_MS = 2_000;

/**
 * Yorum yapay zekâsı şeridi. Sahip kararı 2026-12-16: yapay zekâ (küfür, çelişki, konu, ürün türü, soru) hep açıktır;
 * düğme yalnız özet yazarını açıp kapatır. Yorumlar sayfasında hep durur; diğer yönetici sayfalarında yalnız servis
 * çalışmıyorken görünür. Durum okunamazsa ya da düğme kurulu değilse görünmez.
 */
export default function ReviewAiBar() {
    const { pathname } = useLocation();
    const [power, setPower] = useState<ReviewAiPower | null>(null);
    const [busy, setBusy] = useState(false);
    const [error, setError] = useState("");
    const moving = power?.state === "STARTING";

    const load = useCallback(async () => {
        const result = await fetchReviewAiPower();
        return result.ok ? result.data : null;
    }, []);

    useEffect(() => {
        let active = true;
        const refresh = () => { void load().then((next) => { if (active) setPower(next); }); };
        refresh();
        const timer = window.setInterval(refresh, moving ? FAST_MS : SLOW_MS);
        return () => { active = false; window.clearInterval(timer); };
    }, [load, moving]);

    if (!power || power.state === "DISABLED") return null;
    if (power.state === "ON" && pathname !== "/admin/reviews") return null;

    const toggle = async () => {
        setBusy(true);
        setError("");
        const result = await setReviewAiPower(!power.summaryOn);
        if (result.ok) setPower(result.data);
        else setError(result.message);
        setBusy(false);
    };
    const tone = power.state === "ON" ? "on" : moving ? "moving" : "off";
    const note = NOTES[power.state];

    return (
        <section className={`review-ai-bar ${tone}`} aria-label="Yorum yapay zekâsı">
            <div>
                <strong role="status">Yorum yapay zekâsı: {TITLES[power.state]}</strong>
                <span className="review-ai-bar-count">Sırada bekleyen yorum: {power.pendingReviews}</span>
                {note && <p>{note}</p>}
                <p>Özet yazarı: <strong>{power.summaryOn ? "Açık" : "Kapalı"}</strong></p>
                {error && <p role="alert">{error}</p>}
            </div>
            <button type="button" className={`button button-small ${power.summaryOn ? "button-quiet" : "button-primary"}`} disabled={busy} onClick={() => void toggle()}>
                {power.summaryOn ? "Özeti kapat" : "Özeti aç"}
            </button>
        </section>
    );
}
