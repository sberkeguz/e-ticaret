import { useEffect, useRef, useState, type FormEvent, type KeyboardEvent } from "react";
import type { MyReviewState, NameDisplay, OwnReview } from "../../types/reviews";
import { REVIEW_TEXT_MAX, REVIEW_TEXT_MIN, TEXTS, characterCount, createReview, reviewTextForServer, updateReview } from "../../reviews";

interface ReviewFormProps {
    productId: number;
    nameOptions: MyReviewState["nameOptions"];
    /** Düzenlenen yorum (yoksa yeni yorum yazılır). */
    existing?: OwnReview | null;
    /** Sunucu kaydı kabul etti. */
    onSaved: (review: OwnReview) => void;
    /** Düzenlemeden vazgeçildi (yalnızca düzenlemede düğmesi görünür). */
    onCancel?: () => void;
    /** Açılınca odak yıldız seçicisine verilir (ör. "Düzenle"ye basıldı; odak kaybolmasın). */
    focusOnOpen?: boolean;
}

const NAME_CHOICES: NameDisplay[] = ["FULL", "MASKED", "INITIALS"];

/**
 * Yorum formu: zorunlu yıldız (1–5), isteğe bağlı metin (boşluklar atıldıktan sonra 10–2000 karakter;
 * yalnızca boşluksa metin yok sayılır, null gider), görünen isim seçimi ve canlı önizleme.
 * Yıldız seçici bir radiogroup gibi çalışır: sekme sırasında yalnızca seçili (yoksa ilk) yıldız durur,
 * ok tuşları (ve Home/End) puanı değiştirir ve odağı taşır.
 * Karakter sayacı sunucu gibi sayar: görünmez karakterler sayılmaz, kod noktası sayılır.
 * İsim seçenekleri sunucunun hesapladığı metinlerdir; tam isim yoksa (null) o seçenek pasiftir.
 * Gönderim sürerken düğme pasif ve "Gönderiliyor…" yazar, ikinci tıklama istek atmaz.
 * Hata olursa (ağ dahil) mesaj çıkar ve yazılanlar korunur.
 */
export default function ReviewForm({ productId, nameOptions, existing, onSaved, onCancel, focusOnOpen = false }: ReviewFormProps) {
    const [rating, setRating] = useState(existing?.rating ?? 0);
    const [text, setText] = useState(existing?.text ?? "");
    const initialName = existing?.nameDisplay ?? "MASKED";
    const [nameDisplay, setNameDisplay] = useState<NameDisplay>(initialName === "FULL" && !nameOptions.FULL ? "MASKED" : initialName);
    const [error, setError] = useState("");
    const [sending, setSending] = useState(false);
    const sendingRef = useRef(false);
    const starRefs = useRef<(HTMLButtonElement | null)[]>([]);
    const tabbableStar = rating >= 1 && rating <= 5 ? rating : 1;

    // Açılışta odak sekme sırasındaki yıldıza (seçili olan, yoksa ilk) verilir.
    useEffect(() => {
        if (focusOnOpen) starRefs.current.find((element) => element?.tabIndex === 0)?.focus();
    }, [focusOnOpen]);

    const selectStar = (value: number) => {
        setRating(value);
        starRefs.current[value - 1]?.focus();
    };

    const onStarKey = (event: KeyboardEvent<HTMLButtonElement>) => {
        const current = rating >= 1 ? rating : 0;
        const next = event.key === "ArrowRight" || event.key === "ArrowUp" ? Math.min(5, current + 1)
            : event.key === "ArrowLeft" || event.key === "ArrowDown" ? Math.max(1, current - 1)
                : event.key === "Home" ? 1 : event.key === "End" ? 5 : null;
        if (next === null) return;
        event.preventDefault();
        selectStar(next);
    };

    const submit = async (event: FormEvent<HTMLFormElement>) => {
        event.preventDefault();
        if (sendingRef.current) return;
        if (!Number.isInteger(rating) || rating < 1 || rating > 5) { setError(TEXTS.ratingRequired); return; }
        const trimmed = reviewTextForServer(text);
        const length = characterCount(trimmed);
        if (trimmed && length < REVIEW_TEXT_MIN) { setError(TEXTS.textTooShort); return; }
        if (length > REVIEW_TEXT_MAX) { setError(TEXTS.textTooLong); return; }

        sendingRef.current = true;
        setSending(true);
        setError("");
        const body = { rating, text: trimmed || null, nameDisplay };
        const result = existing ? await updateReview(existing.id, body) : await createReview(productId, body);
        sendingRef.current = false;
        setSending(false);
        if (result.ok) onSaved(result.data);
        else setError(result.message);
    };

    const preview = nameOptions[nameDisplay] ?? nameOptions.MASKED;

    return (
        <form className="review-form" aria-label="Değerlendirme formu" noValidate onSubmit={(event) => { void submit(event); }}>
            <fieldset>
                <legend>Puanınız</legend>
                <div className="review-star-picker" role="radiogroup" aria-label="Puanınız">
                    {[1, 2, 3, 4, 5].map((value) => (
                        <button
                            key={value}
                            ref={(element) => { starRefs.current[value - 1] = element; }}
                            type="button"
                            role="radio"
                            aria-checked={rating === value}
                            tabIndex={value === tabbableStar ? 0 : -1}
                            onKeyDown={onStarKey}
                            aria-label={`${value} yıldız`}
                            className={`review-star-option${value <= rating ? " on" : ""}`}
                            disabled={sending}
                            onClick={() => selectStar(value)}
                        >
                            ★
                        </button>
                    ))}
                </div>
            </fieldset>

            <label className="field">
                <span className="field-label">Yorumunuz (isteğe bağlı)</span>
                <textarea className="textarea" value={text} disabled={sending} onChange={(event) => setText(event.target.value)} />
            </label>
            <div className="review-counter" aria-live="polite">{characterCount(text)} / {REVIEW_TEXT_MAX}</div>

            <fieldset>
                <legend>Görünen isim</legend>
                <div className="review-name-options">
                    {NAME_CHOICES.map((choice) => {
                        const label = nameOptions[choice];
                        const unavailable = !label;
                        return (
                            <label key={choice} className={`review-name-option${unavailable ? " disabled" : ""}`}>
                                <input
                                    type="radio"
                                    name="nameDisplay"
                                    value={choice}
                                    checked={nameDisplay === choice}
                                    disabled={unavailable || sending}
                                    onChange={() => setNameDisplay(choice)}
                                />
                                <span>{label || "Tam isim (ad ve soyad bilginiz eksik)"}</span>
                            </label>
                        );
                    })}
                </div>
                <p className="section-caption review-name-preview">Yorumunuzda görünecek isim: <b>{preview}</b></p>
            </fieldset>

            {error && <p className="error-banner" role="alert">{error}</p>}

            <div className="review-actions">
                <button className="button button-primary" type="submit" disabled={sending}>
                    {sending ? "Gönderiliyor…" : existing ? "Kaydet" : "Gönder"}
                </button>
                {existing && onCancel && (
                    <button className="button button-quiet" type="button" disabled={sending} onClick={onCancel}>Vazgeç</button>
                )}
            </div>
        </form>
    );
}
