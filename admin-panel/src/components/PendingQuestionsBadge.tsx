import { useEffect, useState } from "react";
import { fetchPendingQuestionCount } from "../questions";

export const QUESTIONS_CHANGED_EVENT = "questions-changed";
const POLL_MS = 60_000;

/** Yönetici menüsündeki "Sorular" rozeti: cevap bekleyen soru sayısı (0 ya da okunamazsa görünmez). */
export default function PendingQuestionsBadge() {
    const [count, setCount] = useState(0);

    useEffect(() => {
        let active = true;
        const load = () => {
            void fetchPendingQuestionCount().then((result) => {
                if (active) setCount(result.ok ? Math.max(0, Number(result.data?.count) || 0) : 0);
            });
        };
        load();
        const timer = window.setInterval(load, POLL_MS);
        window.addEventListener(QUESTIONS_CHANGED_EVENT, load);
        return () => {
            active = false;
            window.clearInterval(timer);
            window.removeEventListener(QUESTIONS_CHANGED_EVENT, load);
        };
    }, []);

    if (!count) return null;
    return <span className="side-badge" aria-label={`${count} soru cevap bekliyor`}>{count}</span>;
}
