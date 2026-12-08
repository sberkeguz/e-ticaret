import { useEffect, useState, type CSSProperties } from "react";
import type { AdminProductPage, ProductResponse } from "../types/api";
import { Link, useSearchParams } from "react-router-dom";
import { LOW_STOCK_LIMIT } from "./AdminPanel";
import { apiFetch } from "../api";

const money = (value: number | string | null | undefined): string => Number(value || 0).toLocaleString("tr-TR", { style: "currency", currency: "TRY" });

const readError = async (response: Response, fallback: string): Promise<string> => {
    const body = await response.json().catch(() => null);
    return body?.message || fallback;
};

const PAGE_SIZE = 20;
const SEARCH_DELAY_MS = 300;
type StockFilter = "all" | "in" | "low" | "out";

export default function AdminProducts() {
    const [data, setData] = useState<AdminProductPage | null>(null);
    const [error, setError] = useState("");
    const [search, setSearch] = useState("");
    const [query, setQuery] = useState("");
    const [page, setPage] = useState(0);
    const [reload, setReload] = useState(0);
    const [searchParams] = useSearchParams();
    const [stockFilter, setStockFilter] = useState<StockFilter>(() => {
        const fromUrl = searchParams.get("stock") ?? "";
        return (["all", "in", "low", "out"] as string[]).includes(fromUrl) ? fromUrl as StockFilter : "all";
    });

    // Yazarken her harfte istek gitmesin: yazma durunca aranır, ilk sayfaya dönülür.
    useEffect(() => {
        const next = search.trim();
        if (next === query) return undefined;
        const timer = window.setTimeout(() => { setQuery(next); setPage(0); }, SEARCH_DELAY_MS);
        return () => window.clearTimeout(timer);
    }, [search, query]);

    useEffect(() => {
        let active = true;
        const params = new URLSearchParams({ page: String(page), size: String(PAGE_SIZE), q: query, stock: stockFilter });
        apiFetch(`/api/admin/products?${params}`)
            .then(async (response) => {
                if (!response.ok) throw new Error(await readError(response, "Ürünler yüklenemedi."));
                const loaded = await response.json() as AdminProductPage;
                if (!active) return;
                // Sayfadaki son ürün silindiyse bir önceki sayfaya geç (boş sayfada kalınmaz).
                if (loaded.items.length === 0 && page > 0) {
                    setPage(Math.max(0, loaded.totalPages - 1));
                    return;
                }
                setData(loaded);
                setError("");
            })
            .catch((loadError) => { if (active) setError(loadError.message || "Ürünler yüklenemedi."); });
        return () => { active = false; };
    }, [page, query, stockFilter, reload]);

    const chooseStock = (value: StockFilter) => { setStockFilter(value); setPage(0); };

    const deleteProduct = async (product: ProductResponse) => {
        if (!window.confirm(`"${product.name}" ürünü silinsin mi?`)) return;
        setError("");
        try {
            const response = await apiFetch(`/api/admin/products/${product.id}`, { method: "DELETE" });
            if (!response.ok) throw new Error(await readError(response, "Ürün silinemedi."));
            setReload((value) => value + 1);
        } catch (requestError) {
            setError((requestError as Error).message || "Ürün silinemedi.");
        }
    };

    const counts = data?.counts ?? { all: 0, inStock: 0, lowStock: 0, outOfStock: 0 };
    const products = data?.items ?? [];
    const filtered = query !== "" || stockFilter !== "all";
    const totalPages = Math.max(1, data?.totalPages ?? 1);

    return (
        <>
            <div className="page-heading">
                <div>
                    <div className="eyebrow">KATALOG YÖNETİMİ</div>
                    <h1 className="page-title">Ürünler</h1>
                    <p className="page-subtitle">Ürün kataloğunuzu, fiyatlarınızı ve stok durumunuzu yönetin.</p>
                </div>
                <Link className="button button-primary" to="/admin/products/new">+ Yeni ürün</Link>
            </div>

            <section className="stat-grid" aria-label="Stok filtresi">
                {([
                    { key: "all", value: counts.all, label: "Toplam ürün", icon: "▦", iconStyle: undefined },
                    { key: "in", value: counts.inStock, label: "Stokta bulunan", icon: "✓", iconStyle: { color: "var(--green)", background: "var(--mint)" } },
                    { key: "low", value: counts.lowStock, label: `Az kalan (<${LOW_STOCK_LIMIT})`, icon: "↓", iconStyle: { color: "var(--amber)", background: "#fff4e3" } },
                    { key: "out", value: counts.outOfStock, label: "Stokta olmayan", icon: "!", iconStyle: { color: "var(--red)", background: "#fdecef" } },
                ] as { key: StockFilter; value: number; label: string; icon: string; iconStyle: CSSProperties | undefined }[]).map((card) => (
                    <button
                        key={card.key}
                        type="button"
                        className={`surface stat-card stat-filter${stockFilter === card.key ? " active" : ""}`}
                        aria-pressed={stockFilter === card.key}
                        onClick={() => chooseStock(card.key)}
                    >
                        <span className="stat-icon" style={card.iconStyle}>{card.icon}</span>
                        <span><span className="stat-value">{card.value}</span><span className="stat-label">{card.label}</span></span>
                    </button>
                ))}
            </section>

            <section className="surface surface-pad">
                <div className="toolbar">
                    <div>
                        <h2 className="section-title">Ürün kataloğu</h2>
                        <p className="section-caption">{data ? `${data.totalItems} ürün` : ""}</p>
                    </div>
                    <div className="toolbar-right">
                        <div className="search-field">
                            <span className="search-glyph">⌕</span>
                            <input className="input" aria-label="Ürün ara" placeholder="Ürün, marka veya kategori ara..." value={search} onChange={(event) => setSearch(event.target.value)} />
                        </div>
                        <select className="select" aria-label="Stok durumu" style={{ width: 150 }} value={stockFilter} onChange={(event) => chooseStock(event.target.value as StockFilter)}>
                            <option value="all">Tüm stoklar</option>
                            <option value="in">Stokta olanlar</option>
                            <option value="low">Az kalanlar (&lt;5)</option>
                            <option value="out">Stokta olmayanlar</option>
                        </select>
                    </div>
                </div>
                {error && <p className="error-banner" role="alert">{error}</p>}
                {!data ? (!error && <div className="loading-state">Ürün kataloğu yükleniyor…</div>) : products.length === 0 ? (
                    <div className="empty-state">
                        <div className="empty-icon">▦</div>
                        <h3>{filtered ? "Eşleşen ürün bulunamadı" : "Kataloğunuz henüz boş"}</h3>
                        <p>{filtered ? "Arama veya stok filtresini değiştirmeyi deneyin." : "Mağazanıza ilk ürünü ekleyerek başlayın."}</p>
                        {!filtered && <Link className="button button-primary" to="/admin/products/new">+ İlk ürünü oluştur</Link>}
                    </div>
                ) : (
                    <div className="table-wrap">
                        <table className="data-table">
                            <thead><tr><th>Ürün</th><th>Kategori</th><th>Fiyat</th><th>Stok</th><th>Durum</th><th style={{ textAlign: "right" }}>İşlemler</th></tr></thead>
                            <tbody>
                                {products.map((product) => {
                                    const quantity = Number(product.stock ?? 0);
                                    return (
                                        <tr key={product.id}>
                                            <td>
                                                <div className="product-name-cell">
                                                    <span className="product-thumb">
                                                        {product.imageUrl ? <img src={product.imageUrl} alt="" onError={(event) => { event.currentTarget.style.display = "none"; }} /> : "▦"}
                                                    </span>
                                                    <span><span className="cell-primary">{product.name}{product.testProduct && <span className="badge badge-amber test-badge">Test</span>}</span><span className="cell-sub">{product.brandName || "Markasız"} · #{product.id}</span></span>
                                                </div>
                                            </td>
                                            <td>{(product.categoryNames || []).join(", ") || "—"}</td>
                                            <td className="cell-primary">{money(product.price)}</td>
                                            <td>{quantity}</td>
                                            <td><span className={`badge ${quantity > 0 ? "badge-green" : "badge-amber"}`}>{quantity > 0 ? "Stokta" : "Tükendi"}</span></td>
                                            <td>
                                                <div className="button-row" style={{ justifyContent: "flex-end" }}>
                                                    <Link className="button button-quiet button-small" to={`/admin/products/${product.id}/edit`}>Düzenle</Link>
                                                    <button className="button button-danger button-small" onClick={() => deleteProduct(product)}>Sil</button>
                                                </div>
                                            </td>
                                        </tr>
                                    );
                                })}
                            </tbody>
                        </table>
                    </div>
                )}
                {data && totalPages > 1 && (
                    <nav className="pager" aria-label="Sayfalar">
                        <button type="button" className="button button-quiet button-small" disabled={page === 0} onClick={() => setPage(page - 1)}>Önceki</button>
                        <span className="section-caption">Sayfa {page + 1} / {totalPages}</span>
                        <button type="button" className="button button-quiet button-small" disabled={page + 1 >= totalPages} onClick={() => setPage(page + 1)}>Sonraki</button>
                    </nav>
                )}
            </section>
        </>
    );
}
