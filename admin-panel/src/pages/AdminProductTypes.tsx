import { useEffect, useState } from "react";
import { Link } from "react-router-dom";
import {
    type CategoryTypeInfo, type TypeOption, type UnknownPage, fetchCategoryTypes, fetchTypeOptions, fetchUnknownProducts,
    setCategoryType, setProductType, typeLabels,
} from "../productTypes";
import "../reviews.css";

/**
 * Ürün türleri (adım 15): türü belirsiz ürünlere tür seçme ve kategorilere tür verme. Ürünün türü yorum konularını
 * süzer (ör. telefonda "Lezzet" görünmez) ve ilgisiz yorumları yakalar; türü belirsiz üründe hiçbir şey süzülmez.
 */
export default function AdminProductTypes() {
    const [options, setOptions] = useState<TypeOption[]>([]);
    const [unknown, setUnknown] = useState<UnknownPage | null>(null);
    const [categories, setCategories] = useState<CategoryTypeInfo[] | null>(null);
    const [page, setPage] = useState(0);
    const [reloadKey, setReloadKey] = useState(0);
    const [error, setError] = useState("");
    const [notice, setNotice] = useState("");
    const [busy, setBusy] = useState(false);

    useEffect(() => {
        let active = true;
        void Promise.all([fetchTypeOptions(), fetchUnknownProducts(page), fetchCategoryTypes()]).then(([o, u, c]) => {
            if (!active) return;
            if (o.ok) setOptions(o.data); else setError(o.message);
            if (u.ok) setUnknown(u.data); else setError(u.message);
            if (c.ok) setCategories(c.data); else setError(c.message);
        });
        return () => { active = false; };
    }, [page, reloadKey]);

    async function chooseProduct(productId: number, name: string, type: string) {
        if (!type || busy) return;
        setBusy(true);
        setError("");
        const result = await setProductType(productId, type);
        setBusy(false);
        if (!result.ok) { setError(result.message); return; }
        setNotice(`"${name}" için tür kaydedildi.`);
        setReloadKey((k) => k + 1);
    }

    async function chooseCategory(categoryId: number, name: string, type: string) {
        if (busy) return;
        setBusy(true);
        setError("");
        const result = await setCategoryType(categoryId, type || null);
        setBusy(false);
        if (!result.ok) { setError(result.message); return; }
        setNotice(type ? `"${name}" kategorisinin türü kaydedildi.` : `"${name}" kategorisi yeniden adından tür alıyor.`);
        setReloadKey((k) => k + 1);
    }

    const totalPages = unknown ? Math.max(1, Math.ceil(unknown.total / unknown.size)) : 1;

    return (
        <>
            <div className="page-heading">
                <div>
                    <div className="eyebrow">KATALOG</div>
                    <h1 className="page-title">Ürün türleri</h1>
                    <p className="page-subtitle">
                        Ürünün türü yorumlardaki konuları süzer (ör. telefonda "Lezzet" görünmez). Tür sırayla şuradan gelir:
                        sizin ürüne seçtiğiniz tür, kategori, yapay zekânın ürün adından tahmini. Hiçbiri yoksa tür belirsizdir
                        ve hiçbir konu gizlenmez.
                    </p>
                </div>
            </div>
            {error && <p className="error-banner" role="alert">{error}</p>}
            {notice && <p className="section-caption" role="status">{notice}</p>}

            <section className="surface surface-pad" aria-labelledby="unknown-title">
                <h2 id="unknown-title" className="form-section-title">Türü belirsiz ürünler {unknown && `(${unknown.total})`}</h2>
                {!unknown ? <p className="section-caption">Yükleniyor…</p> : unknown.items.length === 0 ? (
                    <p className="section-caption">Türü belirsiz ürün yok.</p>
                ) : (
                    <ul className="question-list">
                        {unknown.items.map((p) => (
                            <li className="question-item" key={p.productId} aria-label={`Ürün ${p.name}`}>
                                <div className="toolbar">
                                    <Link to={`/admin/products/${p.productId}/edit`}>{p.name}</Link>
                                    {!p.active && <span className="badge badge-amber">Pasif</span>}
                                </div>
                                <p className="section-caption">Kategoriler: {p.categories.length ? p.categories.join(", ") : "yok"}</p>
                                <label className="field">
                                    <span className="field-label">Tür seçin</span>
                                    <select className="select" defaultValue="" disabled={busy}
                                            onChange={(event) => { void chooseProduct(p.productId, p.name, event.target.value); }}>
                                        <option value="" disabled>Seçin…</option>
                                        {options.map((o) => <option key={o.key} value={o.key}>{o.label}</option>)}
                                    </select>
                                </label>
                            </li>
                        ))}
                    </ul>
                )}
                {unknown && totalPages > 1 && (
                    <div className="review-actions">
                        <button className="button button-quiet" type="button" disabled={page === 0} onClick={() => setPage(page - 1)}>Önceki</button>
                        <span className="section-caption">{page + 1} / {totalPages}</span>
                        <button className="button button-quiet" type="button" disabled={page + 1 >= totalPages} onClick={() => setPage(page + 1)}>Sonraki</button>
                    </div>
                )}
            </section>

            <section className="surface surface-pad" aria-labelledby="category-title" style={{ marginTop: 16 }}>
                <h2 id="category-title" className="form-section-title">Kategorilerin türü</h2>
                <p className="section-caption">
                    Tür seçmezseniz kategori adından bulunur (ör. "Meyve" → Gıda). Seçtiğiniz tür, o kategorideki ve alt
                    kategorilerindeki ürünlere geçer.
                </p>
                {!categories ? <p className="section-caption">Yükleniyor…</p> : (
                    <div className="table-wrap"><table className="data-table">
                        <thead><tr><th>Kategori</th><th>Addan bulunan</th><th>Tür</th></tr></thead>
                        <tbody>
                            {categories.map((c) => (
                                <tr key={c.categoryId}>
                                    <td>{c.name}</td>
                                    <td>{c.fromName.length ? typeLabels(c.fromName, options) : "—"}</td>
                                    <td>
                                        <select className="select" aria-label={`${c.name} türü`} value={c.adminType ?? ""} disabled={busy}
                                                onChange={(event) => { void chooseCategory(c.categoryId, c.name, event.target.value); }}>
                                            <option value="">Addan bul</option>
                                            {options.map((o) => <option key={o.key} value={o.key}>{o.label}</option>)}
                                        </select>
                                    </td>
                                </tr>
                            ))}
                        </tbody>
                    </table></div>
                )}
            </section>
        </>
    );
}
