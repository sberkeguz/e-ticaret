import { useEffect, useState } from "react";
import { PENDING_CHANGED_EVENT, fetchPendingCount } from "../../adminReviews";
import "../../reviews.css";

const POLL_MS = 60_000;

/**
 * Yönetici menüsündeki "Yorumlar" öğesinin rozeti: incelemede bekleyen yorum sayısı. 60 sn'de bir ve
 * moderasyon işleminden hemen sonra yeniden sayılır. Sayı 0 ise ya da okunamazsa (hata, ağ kopması) rozet
 * görünmez: eski bir sayı doğru gibi gösterilmez.
 */
export default function PendingReviewsBadge() {
    const [count, setCount] = useState(0);

    useEffect(() => {
        let active = true;
        const load = () => {
            void fetchPendingCount().then((result) => {
                if (active) setCount(result.ok ? Math.max(0, Number(result.data?.count) || 0) : 0);
            });
        };
        load();
        const timer = window.setInterval(load, POLL_MS);
        window.addEventListener(PENDING_CHANGED_EVENT, load);
        return () => {
            active = false;
            window.clearInterval(timer);
            window.removeEventListener(PENDING_CHANGED_EVENT, load);
        };
    }, []);

    if (!count) return null;
    return <span className="side-badge" aria-label={`${count} yorum incelemede`}>{count}</span>;
}
