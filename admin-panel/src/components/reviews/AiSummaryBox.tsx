import { useId, useState } from "react";
import { formatReviewDate } from "../../reviews";
import type { AiSummary, ReviewSummary } from "../../types/reviews";

/** Bu sayıdan az yayındaki metinli yorum varsa kutu gösterilmez (kabul kriteri 56). */
const MIN_TEXT_REVIEWS = 5;
/** Bundan uzun özet (sunucudaki gibi Unicode kod noktasıyla sayılır) kısaltılır ve "Devamını oku" düğmesi çıkar. */
const PREVIEW_LENGTH = 280;

/**
 * Intl.Segmenter olmayan tarayıcı için yaklaşık kullanıcı karakteri: bayrak çifti ya da tek kod noktası ile
 * ona bağlı birleşik işaretler, ten rengi ve etiket karakterleri, ZWJ ile bağlanan emojiler.
 */
const CLUSTER = /(?:\p{RI}{2}|\r\n|[^])(?:[\p{M}\p{Emoji_Modifier}\u{E0020}-\u{E007F}\u200C]|\u200D\p{Extended_Pictographic}?)*/gu;

const codePoints = (text: string): number => [...text].length;

/** Metni kullanıcının tek karakter olarak gördüğü parçalara böler (emoji ve aksan tabanıyla birlikte kalır). */
const clusters = (text: string): string[] =>
    typeof Intl.Segmenter === "function"
        ? Array.from(new Intl.Segmenter("tr", { granularity: "grapheme" }).segment(text), (item) => item.segment)
        : text.match(CLUSTER) ?? [];

/**
 * Metni en fazla PREVIEW_LENGTH kod noktasına, karakter bölmeden ve mümkünse kelime sınırında (her tür boşluk)
 * keser; sondaki boşluk ve noktalamayı atıp "…" ekler.
 */
function preview(text: string): string {
    let cut = "";
    let count = 0;
    for (const cluster of clusters(text)) {
        count += codePoints(cluster);
        if (count > PREVIEW_LENGTH) break;
        cut += cluster;
    }
    // Kesim kelimenin ortasındaysa son boşluğa dönülür; boşluk çok baştaysa (çok uzun kelime) kelime kesilir.
    if (!/^\s/u.test(text.slice(cut.length))) {
        const lastSpace = cut.search(/\s\S*$/u);
        if (lastSpace > cut.length / 2) cut = cut.slice(0, lastSpace);
    }
    return `${cut.replace(/[\s.,;:!?]+$/u, "")}…`;
}

/** "20 yoruma göre, 28 Kasım 2026"; tarih yoksa ya da geçersizse yalnızca "20 yoruma göre". */
function basis({ basedOnReviewCount, generatedAt }: AiSummary): string {
    const dated = Boolean(generatedAt) && !Number.isNaN(Date.parse(generatedAt));
    return `${basedOnReviewCount} yoruma göre${dated ? `, ${formatReviewDate(generatedAt)}` : ""}`;
}

/**
 * "Değerlendirme Özeti" kutusu: müşteri yorumlarından yapay zekâyla üretilmiş özet. Sunucu özet göndermezse
 * (`aiSummary` null), özet metni boşsa ya da yayındaki metinli yorum 5'ten azsa hiç görünmez. Metin düz yazıdır: HTML ya da
 * markdown yorumlanmaz, React metin olarak basar. Uzun metin kısaltılır; "Devamını oku" tamamını açar,
 * "Daha az göster" yeniden kısaltır.
 */
export default function AiSummaryBox({ summary }: { summary: ReviewSummary }) {
    const titleId = useId();
    const textId = useId();
    const [expanded, setExpanded] = useState(false);
    const ai = summary.aiSummary;
    if (!ai?.text.trim() || summary.textCount < MIN_TEXT_REVIEWS) return null;

    const long = codePoints(ai.text) > PREVIEW_LENGTH;
    return (
        <section className="ai-summary" aria-labelledby={titleId}>
            <h3 id={titleId} className="ai-summary-title">Değerlendirme Özeti</h3>
            <p className="ai-summary-caption">Yapay zekâ ile müşteri yorumlarından oluşturuldu</p>
            <p className="ai-summary-caption">{basis(ai)}</p>
            <p id={textId} className="ai-summary-text">{long && !expanded ? preview(ai.text) : ai.text}</p>
            {long && (
                <button type="button" className="button button-quiet ai-summary-more" aria-expanded={expanded} aria-controls={textId}
                    onClick={() => setExpanded((current) => !current)}>
                    {expanded ? "Daha az göster" : "Devamını oku"}
                </button>
            )}
        </section>
    );
}
