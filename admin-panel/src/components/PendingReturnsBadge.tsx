import { useEffect, useState } from "react";
import { apiFetch } from "../api";
import { RETURNS_CHANGED_EVENT } from "../types/returns";
import "../reviews.css";

/** Yönetici menüsündeki "İadeler" rozeti: bekleyen talep sayısı. Okunamazsa ya da 0 ise görünmez. */
export default function PendingReturnsBadge() {
    const [count, setCount] = useState(0);

    useEffect(() => {
        let active = true;
        const load = () => {
            apiFetch("/api/admin/returns/pending-count")
                .then(async (response) => (response.ok ? (await response.json()) as { count: number } : null))
                .then((body) => { if (active) setCount(Math.max(0, Number(body?.count) || 0)); })
                .catch(() => { if (active) setCount(0); });
        };
        load();
        const timer = window.setInterval(load, 60_000);
        window.addEventListener(RETURNS_CHANGED_EVENT, load);
        return () => { active = false; window.clearInterval(timer); window.removeEventListener(RETURNS_CHANGED_EVENT, load); };
    }, []);

    if (!count) return null;
    return <span className="side-badge" aria-label={`${count} iade talebi bekliyor`}>{count}</span>;
}
