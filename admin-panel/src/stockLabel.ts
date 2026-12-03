/**
 * Mağazada görünen stok yazısı (sahip kararı, 2026-12-02): tam sayı yalnızca son 10 adette görünür.
 * 100 ve üstü "100+", 50–99 "50+", 25–49 "25+", 11–24 "10+", 1–10 "Son X adet", yoksa "Tükendi".
 */
export function stockLabel(stock: number): string {
    if (!(stock > 0)) return "Tükendi";
    if (stock <= 10) return `Son ${stock} adet`;
    const step = [100, 50, 25].find((limit) => stock >= limit) ?? 10;
    return `Stokta ${step}+ ürün var`;
}
