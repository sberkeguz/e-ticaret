import { Link, useNavigate } from "react-router-dom";
import { addToCart } from "../cart";
import AddToCart from "./AddToCart";
import FavoriteButton from "./FavoriteButton";
import type { ProductResponse } from "../types/api";
import { formatRating } from "../reviews";
import { stockLabel } from "../stockLabel";
import useLoginGate from "../useLoginGate";

const money = (value: number | string | null | undefined): string => Number(value || 0).toLocaleString("tr-TR", { style: "currency", currency: "TRY" });

/** Kart puanı: "4,8 ★ (166)". Hiç değerlendirme yoksa (sayı 0 ya da ortalama yok) null, kartta puan satırı çıkmaz. */
const ratingText = (product: ProductResponse): string | null =>
    product.ratingCount && product.averageRating != null ? `${formatRating(product.averageRating)} ★ (${product.ratingCount})` : null;

interface StoreProductProps {
    product: ProductResponse;
    scrollOnOpen?: boolean;
}

export default function StoreProduct({ product, scrollOnOpen = false }: StoreProductProps) {
    const navigate = useNavigate();
    const quantity = Number(product.stock ?? 0);
    const requireLogin = useLoginGate();
    const rating = ratingText(product);
    return (
        // Kartın tamamı fareyle tıklanınca ürüne gider (kolaylık); klavye ve ekran okuyucu için asıl yol
        // ürün adındaki bağlantıdır. Bağlantıya ve eylem alanına (sepet, hemen al) yapılan tıklamalar kartın
        // tıklaması sayılmaz. Eylem alanı fare kartın üzerine ya da klavye odağı karta gelince görselin alt kısmında açılır; ad, fiyat
        // ve stok satırının üstüne binmez, böylece ad fareyle tıklanabilir kalır.
        <article className="surface store-product" onClick={(event) => {
            if ((event.target as Element).closest("a, .store-product-actions")) return;
            void navigate(`/product/${product.id}`);
            if (scrollOnOpen) window.scrollTo(0, 0);
        }} style={{ cursor: "pointer" }}>
            <FavoriteButton product={product} />
            <div className="store-product-image">
                {product.imageUrl ? <img src={product.imageUrl} alt={product.name} onError={(event) => { event.currentTarget.style.display = "none"; }} /> : "▦"}
            </div>
            <div className="store-product-content">
                <div className="store-product-title">
                    <h3 className="store-product-name"><Link to={`/product/${product.id}`} onClick={() => { if (scrollOnOpen) window.scrollTo(0, 0); }}>{product.name}</Link>{product.testProduct && <span className="badge badge-amber test-badge" title="Bu ürünü sadece yöneticiler görür">Test</span>}</h3>
                    {product.brandName && <div className="store-product-brand">{product.brandName}</div>}
                    {rating && <div className="store-product-rating">{rating}</div>}
                </div>
                <div className="store-product-bottom">
                    <span className="store-price">{money(product.price)}</span>
                    <span className={`store-stock${quantity <= 0 ? " out" : ""}`}>{stockLabel(quantity)}</span>
                </div>
            </div>
            <div className="store-product-actions">
                <AddToCart product={product} className="button button-quiet button-small" />
                <button className="button button-primary button-small" disabled={quantity <= 0}
                    onClick={(event) => {
                        event.stopPropagation();
                        requireLogin(() => { if (addToCart(product)) void navigate("/checkout"); });
                    }}>Hemen al</button>
            </div>
        </article>
    );
}
