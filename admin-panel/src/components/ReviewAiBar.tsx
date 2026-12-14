import { useCallback, useEffect, useState } from "react";
import { useLocation } from "react-router-dom";
import { type ReviewAiPower, type ReviewAiState, fetchReviewAiPower, setReviewAiPower } from "../adminReviewAi";
import "../reviews.css";

const TITLES: Record<Exclude<ReviewAiState, "DISABLED">, string> = {
    OFF: "Kapalı", STARTING: "Açılıyor…", ON: "Açık", STOPPING: "Kapanıyor…", ERROR: "Hata", NO_RESPONSE: "Servis yanıt vermiyor",
};
const NOTES: Partial<Record<ReviewAiState, string>> = {
    OFF: "Yeni yorumlarda küfür, çelişki ve konu kontrolü yapılmıyor; açınca bekleyenler sırayla incelenir.",
    ERROR: "Yapay zekâ başlatılamadı ya da durdu. Bir dakika içinde kendiliğinden yeniden denenir.",
    NO_RESPONSE: "Yapay zekâ servisi çalışmıyor olabilir. Siteyi baslat.ps1 ile yeniden başlatın.",
};
const SLOW_MS = 10_000;
/** Açılırken ve kapanırken durum daha sık sorulur. */
const FAST_MS = 2_000;

/**
 * Yorum yapay zekâsının aç/kapat şeridi. Yorumlar sayfasında hep durur; diğer yönetici sayfalarında yalnız yapay
 * zekâ açık DEĞİLKEN görünür (açmayı unutmamak için). Durum okunamazsa ya da düğme kurulu değilse görünmez.
 */
export default function ReviewAiBar() {
    const { pathname } = useLocation();
    const [power, setPower] = useState<ReviewAiPower | null>(null);
    const [busy, setBusy] = useState(false);
    const [error, setError] = useState("");
    const moving = power?.state === "STARTING" || power?.state === "STOPPING";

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
        const result = await setReviewAiPower(!power.wanted);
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
                {error && <p role="alert">{error}</p>}
            </div>
            <button type="button" className={`button button-small ${power.wanted ? "button-quiet" : "button-primary"}`} disabled={busy} onClick={() => void toggle()}>
                {power.wanted ? "Kapat" : "Aç"}
            </button>
        </section>
    );
}
