import { useEffect, useState } from "react";
import { type ApiResult, fetchReviewTopics, type ReviewTopicCount } from "../../reviews";

interface ReviewTopicChipsProps {
    productId: number;
    topic: number | null;
    onTopic: (topic: number | null) => void;
    /** Konuların kaynağı; varsayılan yorum konuları. Soru-cevap bölümü soru konularını verir. */
    load?: (productId: number) => Promise<ApiResult<ReviewTopicCount[]>>;
}

/**
 * Konu süzgeci: ürünün yorumlarında (ya da sorularında) geçen konular ("Kargo (12)" gibi). Konuları yapay zekâ atar;
 * müşteri yalnız süzer, konu atayamaz. Konu yoksa ya da yüklenemezse hiçbir şey gösterilmez (süzgeç isteğe bağlıdır).
 * URL'deki konu artık listede yoksa (kapandı, birleşti) süzgeç kaldırılır.
 */
export default function ReviewTopicChips({ productId, topic, onTopic, load = fetchReviewTopics }: ReviewTopicChipsProps) {
    const [topics, setTopics] = useState<ReviewTopicCount[] | null>(null);

    useEffect(() => {
        let active = true;
        void load(productId).then((result) => {
            if (active) setTopics(result.ok ? result.data : []);
        });
        return () => { active = false; };
    }, [productId, load]);

    useEffect(() => {
        if (topics && topic && !topics.some((item) => item.id === topic)) onTopic(null);
    }, [topics, topic, onTopic]);

    if (!topics || topics.length === 0) return null;

    return (
        <ul className="review-topics" aria-label="Konuya göre süz">
            <li>
                <button type="button" className="review-topic" aria-pressed={topic === null} onClick={() => onTopic(null)}>
                    Tümü
                </button>
            </li>
            {topics.map((item) => (
                <li key={item.id}>
                    <button type="button" className="review-topic" aria-pressed={topic === item.id}
                        onClick={() => onTopic(topic === item.id ? null : item.id)}>
                        {item.name}<span className="review-topic-count">({item.count})</span>
                    </button>
                </li>
            ))}
        </ul>
    );
}
