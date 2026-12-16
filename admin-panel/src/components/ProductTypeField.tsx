import { useEffect, useState } from "react";
import {
    type ProductTypeInfo, SOURCE_LABEL, type TypeOption, fetchProductType, fetchTypeOptions, setProductType, typeLabels,
} from "../productTypes";

/** Ürün düzenleme sayfasında ürünün türü, kaynağı ve admin seçimi (adım 15). Ürün formundan ayrı kaydedilir. */
export default function ProductTypeField({ productId }: { productId: string }) {
    const [info, setInfo] = useState<ProductTypeInfo | null>(null);
    const [options, setOptions] = useState<TypeOption[]>([]);
    const [error, setError] = useState("");
    const [busy, setBusy] = useState(false);

    useEffect(() => {
        let active = true;
        void Promise.all([fetchProductType(productId), fetchTypeOptions()]).then(([t, o]) => {
            if (!active) return;
            if (t.ok) setInfo(t.data); else setError(t.message);
            if (o.ok) setOptions(o.data); else setError(o.message);
        });
        return () => { active = false; };
    }, [productId]);

    async function choose(type: string) {
        setBusy(true);
        setError("");
        const result = await setProductType(productId, type || null);
        setBusy(false);
        if (result.ok) setInfo(result.data); else setError(result.message);
    }

    return (
        <section className="surface surface-pad" aria-labelledby="product-type-title" style={{ marginTop: 16 }}>
            <h2 id="product-type-title" className="form-section-title">Ürün türü</h2>
            {error && <p className="error-banner" role="alert">{error}</p>}
            {!info ? <p className="section-caption">Yükleniyor…</p> : (
                <>
                    <p className="section-caption" role="status">
                        Şu anki tür: <b>{info.types.length ? typeLabels(info.types, options) : "belirsiz"}</b> ({SOURCE_LABEL[info.source]}
                        {info.source === "AI" && info.confidence !== null ? `, %${Math.round(info.confidence * 100)} emin` : ""}).
                        Tür, yorumlarda hangi konuların görüneceğini belirler.
                    </p>
                    <label className="field">
                        <span className="field-label">Türü siz seçin</span>
                        <select className="select" value={info.adminType ?? ""} disabled={busy}
                                onChange={(event) => { void choose(event.target.value); }}>
                            <option value="">Otomatik (kategori, sonra yapay zekâ)</option>
                            {options.map((o) => <option key={o.key} value={o.key}>{o.label}</option>)}
                        </select>
                    </label>
                </>
            )}
        </section>
    );
}
