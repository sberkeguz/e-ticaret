import { expect, test, type Page } from "@playwright/test";
import { mockBackend, newState, trackConsoleErrors } from "./mock-api";

/** QA: misafir mağazayı kırma denemeleri (dönüş adresi atlatma, döngü, rol, düşmüş oturum). */

const guest = () => newState({ guest: true });

async function login(page: Page) {
    await page.getByLabel("Kullanıcı adı").fill("musteri");
    await page.getByLabel("Şifre").fill("Parola-123");
    await page.getByRole("button", { name: /Giriş yap/ }).click();
}

const ORIGIN = "http://localhost:5179";

// safeNext atlatma denemeleri: girişten sonra hiçbir koşulda site dışına çıkılmamalı.
const tricky = [
    "/\t/evil.com",
    "/%2F%2Fevil.com",
    "/%5Cevil.com",
    "/%5C%5Cevil.com",
    "javascript:alert(1)",
    "JaVaScRiPt:alert(1)",
    "/／／evil.com",
    "/。evil.com",
    "\\\\evil.com",
    " //evil.com",
    "/..//evil.com",
    "/./\\evil.com",
    "/home?next=//evil.com",
    `/${"a".repeat(2_000)}`,
];
for (const bad of tricky) {
    test(`QA: dönüş adresi atlatma denemesi site içinde kalır: ${JSON.stringify(bad).slice(0, 40)}`, async ({ page }) => {
        await mockBackend(page, guest());
        const dialogs: string[] = [];
        page.on("dialog", (dialog) => { dialogs.push(dialog.message()); void dialog.dismiss(); });
        await page.goto(`/login?next=${encodeURIComponent(bad)}`);
        await login(page);
        await expect(page).not.toHaveURL(/\/login/);
        expect(new URL(page.url()).origin).toBe(ORIGIN);
        expect(dialogs).toEqual([]);
    });
}

/**
 * HATA: safeNext giriş/kayıt sayfasını yalnız küçük harf ve kodlanmamış haliyle yakalıyor; React Router
 * yolları büyük/küçük harf duyarsız ve yüzde kodunu çözerek eşleştiriyor. Girişten sonra kullanıcı
 * yine giriş formunda kalıyor (loginRedirect.ts:14 "girişten sonra yine girişe dönülmesin" kuralı).
 */
for (const loop of ["/LOGIN", "/Login?next=%2Fhome", "/%6Cogin", "/REGISTER"]) {
    test(`QA: girişten sonra yine giriş/kayıt sayfasına dönülmez: ${loop}`, async ({ page }) => {
        await mockBackend(page, guest());
        await page.goto(`/login?next=${encodeURIComponent(loop)}`);
        await login(page);
        await expect(page).toHaveURL("/home");
        await expect(page.getByLabel("Şifre")).toHaveCount(0);
    });
}

test("QA: USER, next=/admin/users ile girerse yönetim sayfasına değil mağazaya gider", async ({ page }) => {
    await mockBackend(page, guest());
    await page.goto("/admin/users");
    await expect(page).toHaveURL("/login?next=%2Fadmin%2Fusers");
    await login(page);
    await expect(page).toHaveURL("/home");
});

test("QA: misafir çift tıklama: sepete ekle iki kez basılınca sayfada kalır, sepet yalnız tarayıcıda", async ({ page }) => {
    const state = await mockBackend(page, guest());
    await page.goto("/product/1");
    await page.getByRole("button", { name: "Sepete ekle" }).dblclick();
    await expect(page).toHaveURL("/product/1");
    const cart = await page.evaluate(() => JSON.parse(localStorage.getItem("cart") ?? "[]") as { id: number; quantity: number }[]);
    expect(cart.map((item) => item.id)).toEqual([1]);
    expect(state.cart).toEqual([]);
    expect(state.guestRequestsWithToken).toEqual([]);
});

test("QA: çıkış yapınca misafir menüsü görünür, token'lı istek gitmez", async ({ page }) => {
    const state = await mockBackend(page, newState());
    await page.goto("/home");
    await page.getByRole("button", { name: "Hesap menüsünü aç" }).click();
    await page.getByRole("dialog", { name: "Hesap menüsü" }).getByRole("button", { name: "Çıkış yap" }).click();
    // Sahip isteği: çıkış artık giriş sayfasını değil mağazanın ana sayfasını açar.
    await expect(page).toHaveURL("/home");
    state.guest = true;
    await page.goto("/home");
    await expect(page.getByRole("article").first()).toBeVisible();
    await page.getByRole("button", { name: "Hesap menüsünü aç" }).click();
    await expect(page.getByRole("dialog", { name: "Hesap menüsü" }).getByRole("link", { name: "Giriş yap" })).toBeVisible();
    expect(state.guestRequestsWithToken).toEqual([]);
});

/**
 * Oturumu düşmüş kullanıcı (localStorage'da kullanıcı adı var, yenileme reddediliyor) herkese açık
 * /home'da girişli görünüp kalmamalı. Sahip isteği ("açılışta giriş ekranı yerine /home") gereği giriş
 * sayfasına atılmaz: yerel oturum temizlenir, sayfa misafir olarak açık kalır, menüde "Giriş yap" görünür,
 * hata bandı çıkmaz. Yenileme en fazla bir tur (2 deneme) yapılır. Menüden girişten sonra mağazaya döner.
 */
test("QA: oturumu düşmüş kullanıcı /home'da misafir olarak kalır, yenileme tekrar tekrar denenmez", async ({ page }) => {
    const errors = trackConsoleErrors(page);
    const state = await mockBackend(page, newState({ refreshFails: true }));
    let refreshCalls = 0;
    page.on("request", (request) => { if (request.url().endsWith("/api/auth/refresh")) refreshCalls += 1; });
    await page.goto("/home");
    await expect(page.getByRole("article").first()).toBeVisible();
    await page.getByRole("button", { name: "Hesap menüsünü aç" }).click();
    const menu = page.getByRole("dialog", { name: "Hesap menüsü" });
    await expect(menu.getByRole("link", { name: "Giriş yap" })).toBeVisible();
    await expect(menu.getByRole("button", { name: "Çıkış yap" })).toHaveCount(0);
    await expect(page).toHaveURL("/home");
    await expect(page.getByRole("alert")).toHaveCount(0);
    expect(await page.evaluate(() => localStorage.getItem("username"))).toBeNull();
    expect(refreshCalls, "yenileme deneme sayısı").toBeLessThanOrEqual(2);

    await menu.getByRole("link", { name: "Giriş yap" }).click();
    await expect(page).toHaveURL("/login?next=%2Fhome");
    await login(page);
    await expect(page).toHaveURL("/home");
    await expect(page.getByRole("article").first()).toBeVisible();
    expect(state.unknown).toEqual([]);
    expect(errors).toEqual([]);
});

/** Ürün detayında da aynı: oturum düşmüşse sayfa misafir olarak açık kalır. */
test("QA: oturumu düşmüş kullanıcı ürün detayında misafir olarak kalır", async ({ page }) => {
    await mockBackend(page, newState({ refreshFails: true }));
    await page.goto("/product/1");
    await expect(page.getByRole("heading", { level: 1, name: "Elma" })).toBeVisible();
    await page.getByRole("button", { name: "Hesap menüsünü aç" }).click();
    await expect(page.getByRole("dialog", { name: "Hesap menüsü" }).getByRole("link", { name: "Giriş yap" })).toBeVisible();
    await expect(page).toHaveURL("/product/1");
});

/** Korumalı sayfada bugünkü gibi giriş sayfasına kaldığı yerle gidilir. */
test("QA: oturumu düşmüş kullanıcı korumalı sayfada giriş sayfasına gider", async ({ page }) => {
    await mockBackend(page, newState({ refreshFails: true }));
    await page.goto("/orders");
    await expect(page).toHaveURL("/login?next=%2Forders");
});

test("QA: girişli kullanıcı /login?next= açarsa giriş formu döngüye girmez", async ({ page }) => {
    await mockBackend(page, newState());
    await page.goto("/login?next=%2Forders");
    await login(page);
    await expect(page).toHaveURL("/orders");
});

/**
 * HATA (düşük): giriş sayfasındaki logo /login, kayıt sayfasındaki /register adresine gidiyor (Login.tsx:49, Register.tsx:42).
 * Mağaza artık misafire açık; "Giriş yap"a basıp vazgeçen misafirin mağazaya dönecek bağlantısı yok.
 */
for (const path of ["/login?next=%2Fproduct%2F1", "/register?next=%2Fproduct%2F1"]) {
    test(`QA: ${path.split("?")[0]} sayfasındaki logo misafiri mağazaya götürür`, async ({ page }) => {
        await mockBackend(page, guest());
        await page.goto(path);
        await page.getByRole("link", { name: /E-Ticaret/ }).click();
        await expect(page).toHaveURL("/home");
    });
}
