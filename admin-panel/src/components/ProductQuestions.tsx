import { type FormEvent, useCallback, useEffect, useId, useState } from "react";
import {
    QUESTION_MAX, QUESTION_MIN, type QuestionPage, askQuestion, fetchQuestionTopics, fetchQuestions, formatDate,
    questionLength,
} from "../questions";
import ReviewTopicChips from "./reviews/ReviewTopicChips";
import "../reviews.css";

/**
 * Ürün sayfasındaki "Soru & Cevap" bölümü. Herkes (misafir dahil) soru sorabilir; soru admin cevaplayınca
 * görünür. Giriş yapmış kullanıcı kendi bekleyen sorularını görür. Cevaplanmış sorular konuya göre süzülebilir
 * (konuları yapay zekâ verir, yorumlarla aynı konu listesi).
 */
export default function ProductQuestions({ productId }: { productId: number }) {
    const titleId = useId();
    const [page, setPage] = useState(0);
    const [topic, setTopic] = useState<number | null>(null);
    const chooseTopic = useCallback((value: number | null) => { setTopic(value); setPage(0); }, []);
    const [data, setData] = useState<QuestionPage | null>(null);
    const [loadError, setLoadError] = useState<string | null>(null);
    const [text, setText] = useState("");
    const [sending, setSending] = useState(false);
    const [formError, setFormError] = useState<string | null>(null);
    const [sent, setSent] = useState(false);

    const [reloadKey, setReloadKey] = useState(0);
    const reload = () => setReloadKey((k) => k + 1);

    useEffect(() => {
        let active = true;
        void fetchQuestions(productId, page, topic).then((result) => {
            if (!active) return;
            if (result.ok) { setData(result.data); setLoadError(null); }
            else setLoadError(result.message);
        });
        return () => { active = false; };
    }, [productId, page, topic, reloadKey]);

    async function submit(event: FormEvent) {
        event.preventDefault();
        if (sending) return;
        const length = questionLength(text);
        if (length < QUESTION_MIN || length > QUESTION_MAX) {
            setFormError(`Soru en az ${QUESTION_MIN}, en çok ${QUESTION_MAX} karakter olmalı.`);
            return;
        }
        setSending(true);
        setFormError(null);
        const result = await askQuestion(productId, text.trim());
        setSending(false);
        if (!result.ok) {
            setFormError(result.message);
            return;
        }
        setText("");
        setSent(true);
        reload();
    }

    const totalPages = data ? Math.max(1, Math.ceil(data.total / data.size)) : 1;

    return (
        <section className="surface reviews questions" id="questions" aria-labelledby={titleId}>
            <h2 id={titleId} className="section-title">Soru &amp; Cevap{data && data.total > 0 ? ` (${data.total})` : ""}</h2>

            <form className="review-form" aria-label="Soru formu" noValidate onSubmit={(event) => { void submit(event); }}>
                <label className="field">
                    <span className="field-label">Bu ürünle ilgili sorunuzu yazın</span>
                    <textarea className="textarea" value={text} disabled={sending} maxLength={QUESTION_MAX + 50}
                              onChange={(event) => { setText(event.target.value); setSent(false); }} />
                </label>
                <div className="review-counter" aria-live="polite">{questionLength(text)} / {QUESTION_MAX}</div>
                {formError && <p className="error-banner" role="alert">{formError}</p>}
                {sent && <p className="section-caption" role="status">Sorunuz alındı. Mağaza cevapladığında burada yayınlanacak.</p>}
                <div className="review-actions">
                    <button className="button button-primary" type="submit" disabled={sending}>
                        {sending ? "Gönderiliyor…" : "Soru sor"}
                    </button>
                </div>
            </form>

            {loadError && (
                <div className="review-error" role="alert">
                    {loadError}
                    <button className="button button-quiet" type="button" onClick={reload}>Tekrar dene</button>
                </div>
            )}

            {data && data.mine.length > 0 && (
                <div className="question-mine">
                    <h3 className="field-label">Sorularınız</h3>
                    <ul className="question-list">
                        {data.mine.map((q) => (
                            <li key={q.id} className="question-item">
                                <p className="question-text">{q.question}</p>
                                <p className="section-caption">
                                    {formatDate(q.askedAt)} · {q.status === "REJECTED" ? "Yayınlanmadı" : "Cevap bekleniyor"}
                                </p>
                            </li>
                        ))}
                    </ul>
                </div>
            )}

            <ReviewTopicChips productId={productId} topic={topic} onTopic={chooseTopic} load={fetchQuestionTopics} />

            {data && data.total === 0 && !loadError && (
                <p className="section-caption">
                    {topic ? "Bu konuda cevaplanmış soru yok." : "Bu ürün için henüz cevaplanmış soru yok. İlk soruyu siz sorun."}
                </p>
            )}

            {data && data.items.length > 0 && (
                <ul className="question-list">
                    {data.items.map((q) => (
                        <li key={q.id} className="question-item">
                            <p className="question-text"><b>Soru:</b> {q.question}</p>
                            <p className="section-caption">{q.askerName} · {formatDate(q.askedAt)}</p>
                            <div className="question-answer">
                                <p><b>Mağaza cevabı:</b> {q.answer}</p>
                                <p className="section-caption">{formatDate(q.answeredAt)}</p>
                            </div>
                        </li>
                    ))}
                </ul>
            )}

            {data && totalPages > 1 && (
                <div className="review-actions">
                    <button className="button button-quiet" type="button" disabled={page === 0} onClick={() => setPage(page - 1)}>Önceki</button>
                    <span className="section-caption">{page + 1} / {totalPages}</span>
                    <button className="button button-quiet" type="button" disabled={page + 1 >= totalPages} onClick={() => setPage(page + 1)}>Sonraki</button>
                </div>
            )}
        </section>
    );
}
