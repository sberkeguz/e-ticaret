import { clearSessionStorage } from "./favorites";
import type { ApiError } from "./types/api";
import { currentPath, isPublicPath, loginPath } from "./loginRedirect";
import { getAccessToken, isLoggedIn, refreshSession, setAccessToken } from "./session";

const API_URL = "";

/** Token varsa Authorization başlığını ekler; yoksa (misafir) başlık hiç gönderilmez. */
function send(path: string, options: RequestInit): Promise<Response> {
    const token = getAccessToken();
    return fetch(API_URL + path, {
        ...options,
        headers: {
            "Content-Type": "application/json",
            ...(token ? { Authorization: `Bearer ${token}` } : {}),
            ...options.headers,
        },
    });
}

/**
 * Oturum düştü ama kullanıcı misafire açık bir sayfada (ana sayfa, ürün detayı): giriş sayfasına
 * yönlendirilmez, sayfa misafir olarak açık kalır. Bu hata yalnızca isteği başlatan koda "işlem
 * yapılmadı" der; kullanıcıya hata olarak gösterilmez.
 */
export class SessionEndedError extends Error {
    constructor() {
        super("Oturum sona erdi");
        this.name = "SessionEndedError";
    }
}

/** Yerel oturumu kapatır ve açık bileşenlere (menü, sepet sayısı, favoriler) haber verir. */
function endLocalSession(): void {
    setAccessToken(null);
    clearSessionStorage();
    window.dispatchEvent(new Event("username-changed"));
    window.dispatchEvent(new Event("cart-changed"));
    window.dispatchEvent(new Event("favorites-changed"));
}

/** Backend'e istek: erişim token'ını ekler, süresi dolmuşsa bir kez yenileyip tekrar dener. */
export async function apiFetch(path: string, options: RequestInit = {}): Promise<Response> {
    // Sayfa yeni açıldıysa bellekte token yoktur: önce yenileme çereziyle alınır. Yenileme olmazsa ve
    // misafire açık bir sayfadaysak oturum yerelde kapatılır; istek misafir olarak (token'sız) gider.
    if (!getAccessToken() && isLoggedIn() && !(await refreshSession()) && isPublicPath(window.location.pathname)) {
        endLocalSession();
    }

    let res = await send(path, options);
    // Erişim token'ının süresi dolmuş olabilir (sunucu 401 TOKEN_INVALID der): bir kez yenileyip tekrar dene.
    if (res.status === 401 && isLoggedIn() && await refreshSession()) {
        res = await send(path, options);
    }

    if (res.status === 401 || res.status === 403) {
        const body: Partial<ApiError> | null = await res.clone().json().catch(() => null);

        // Kodsuz 401/403 ya da yenilemeden sonra hâlâ TOKEN_INVALID: oturum yok ya da düştü. Girişten
        // sonra bu sayfaya dönülür. Misafir token göndermediği için okuma uçlarında buraya düşmez.
        // Misafire açık sayfada yönlendirme yapılmaz: sayfa misafir olarak açık kalır. Korumalı
        // sayfada giriş sayfasına gidilir.
        if (!body?.code || body.code === "TOKEN_INVALID") {
            endLocalSession();
            if (isPublicPath(window.location.pathname)) throw new SessionEndedError();
            window.location.href = loginPath(currentPath());
            throw new Error("Oturum geçersiz");
        }
    }

    return res;
}
