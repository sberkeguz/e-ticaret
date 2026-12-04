// Girişten sonra kaldığı yere dönme: giriş sayfası ?next=<yol> ile açılır.

/**
 * Dönüş adresi yalnızca site içi bir yol olabilir: "/" ile başlar, "//" ya da "/\" ile başlamaz
 * (tarayıcı bunları başka siteye giden adres sayar) ve boşluk/kontrol karakteri içermez.
 * Giriş ve kayıt sayfaları da dönüş adresi olamaz (girişten sonra yine girişe dönülmesin). Yönlendirici
 * yolları büyük/küçük harf duyarsız ve yüzde kodunu çözerek eşleştirdiği için bu denetim, yol kısmı
 * çözülüp küçük harfe çevrilerek yapılır (/LOGIN, /%6Cogin de reddedilir); çözülemeyen yol reddedilir.
 * Geçersizse null döner; çağıran varsayılan sayfaya gider.
 */
export function safeNext(raw: string | null | undefined): string | null {
    if (!raw || !raw.startsWith("/")) return null;
    if (raw.startsWith("//") || raw.startsWith("/\\")) return null;
    // eslint-disable-next-line no-control-regex
    if (/[\s\u0000-\u001f\u007f]/.test(raw)) return null;
    let path: string;
    try {
        path = decodeURIComponent(raw.split(/[?#]/, 1)[0] ?? "").toLowerCase();
    } catch {
        return null;
    }
    // Çözülmüş yol da site dışına (//, /\) işaret etmemeli.
    if (path.startsWith("//") || path.startsWith("/\\")) return null;
    if (/^\/(login|register)(?:[/?#]|$)/.test(path)) return null;
    return raw;
}

/** Giriş sayfasının adresi; geçerli bir dönüş yolu verilirse ?next= ile eklenir. */
export function loginPath(next?: string | null): string {
    const target = safeNext(next);
    return target ? `/login?next=${encodeURIComponent(target)}` : "/login";
}

/** Kayıt sayfasının adresi; dönüş yolu girişe taşınsın diye ?next= ile eklenir. */
export function registerPath(next?: string | null): string {
    const target = safeNext(next);
    return target ? `/register?next=${encodeURIComponent(target)}` : "/register";
}

/** Tarayıcıdaki şu anki yol ve sorgu (ör. "/home?q=elma"). */
export function currentPath(): string {
    return window.location.pathname + window.location.search;
}

/**
 * Misafire açık mağaza sayfası mı (ana sayfa, ürün detayı, sepet, ödeme, misafir sipariş takibi)?
 * Yönlendirici yolları büyük/küçük harf duyarsız eşleştirdiği için karşılaştırma küçük harfle yapılır.
 */
export function isPublicPath(pathname: string): boolean {
    const path = pathname.toLowerCase();
    return /^\/(home|cart|checkout)\/?$/.test(path) || /^\/(product|track)\/[^/]+\/?$/.test(path);
}
