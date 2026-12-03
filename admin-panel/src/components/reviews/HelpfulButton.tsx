import { useRef, useState } from "react";
import { TEXTS, useLoggedIn, useRole, voteReview } from "../../reviews";

interface HelpfulButtonProps {
    reviewId: number;
    helpfulCount: number;
    votedByMe: boolean;
    /** Kullanıcının kendi yorumu: düğme pasif, ipucu görünür. */
    mine: boolean;
}

/**
 * "Faydalı (12)" düğmesi. Basınca oy verilir (PUT), işaretliyken basınca geri alınır (DELETE); sayı ve
 * işaret sunucunun cevabından alınır. İstek sürerken düğme kilitlidir (çift tıklama ikinci istek atmaz).
 * Misafir basarsa istek atılmaz, "Oy vermek için giriş yapmalısınız." yazar. Kendi yorumunda ve yöneticide pasiftir.
 */
export default function HelpfulButton({ reviewId, helpfulCount, votedByMe, mine }: HelpfulButtonProps) {
    const loggedIn = useLoggedIn();
    const admin = useRole() === "ADMIN";
    const [count, setCount] = useState(helpfulCount);
    const [voted, setVoted] = useState(votedByMe);
    const [busy, setBusy] = useState(false);
    const [message, setMessage] = useState("");
    const sending = useRef(false);

    const hint = mine ? TEXTS.ownVote : admin && loggedIn ? TEXTS.adminVote : "";

    const toggle = async () => {
        if (!loggedIn) {
            setMessage(TEXTS.loginToVote);
            return;
        }
        if (sending.current) return;
        sending.current = true;
        setBusy(true);
        setMessage("");
        const result = await voteReview(reviewId, !voted);
        if (result.ok) {
            setCount(result.data.helpfulCount);
            setVoted(result.data.votedByMe);
        } else {
            setMessage(result.message);
        }
        sending.current = false;
        setBusy(false);
    };

    return (
        <div className="review-helpful">
            <button
                type="button"
                className={`button button-quiet review-helpful-button${voted ? " voted" : ""}`}
                aria-pressed={voted}
                disabled={Boolean(hint) || busy}
                title={hint || undefined}
                onClick={() => { void toggle(); }}
            >
                {voted ? `Faydalı buldun ✓ (${count})` : `Faydalı (${count})`}
            </button>
            {(hint || message) && <span className="review-hint" role="status">{message || hint}</span>}
        </div>
    );
}
