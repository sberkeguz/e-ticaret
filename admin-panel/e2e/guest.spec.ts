import { expect, test, type Page } from "@playwright/test";
import { mockBackend, newState, trackConsoleErrors } from "./mock-api";

/** Misafir mağaza: giriş yapmadan gezinme, girişli işlemde giriş sayfasına gidip geri dönme. */

const guest = () => newState({ guest: true });

async function login(page: Page) {
    await page.getByLabel("Kullanıcı adı").fill("musteri");
    await page.getByLabel("Şifre").fill("Parola-123");
    await page.getByRole("button", { name: /Giriş yap/ }).click();
}

const appleCard = (page: Page) => page.getByRole("article").filter({ has: page.getByRole("heading", { name: "Elma" }) });

test("misafir: kök adres ve bilinmeyen adres ana sayfaya gider, ürünler token'sız yüklenir", async ({ page }) => {
    const errors = trackConsoleErrors(page);
    const state = await mockBackend(page, guest());

    await page.goto("/");
    await expect(page).toHaveURL("/home");
    await expect(appleCard(page)).toBeVisible();

    await page.goto("/boyle-bir-sayfa-yok");
    await expect(page).toHaveURL("/home");
    await expect(appleCard(page)).toBeVisible();

    expect(state.guestRequestsWithToken).toEqual([]);
    expect(state.unknown).toEqual([]);
    expect(errors).toEqual([]);
});

test("misafir: ürün detayı açılır", async ({ page }) => {
    const state = await mockBackend(page, guest());
    await page.goto("/home");
    // Fareyle kartın üstüne gelince eylem alanı başlığın üstünü örter; ürün adı bağlantısı klavyeyle açılır.
    await appleCard(page).getByRole("link", { name: "Elma" }).press("Enter");

    await expect(page).toHaveURL("/product/1");
    await expect(page.getByRole("heading", { level: 1, name: "Elma" })).toBeVisible();
    expect(state.guestRequestsWithToken).toEqual([]);
    expect(state.unknown).toEqual([]);
});

test("misafir menüsü: giriş yap ve hesap oluştur; girişli menü öğeleri yok", async ({ page }) => {
    await mockBackend(page, guest());
    await page.goto("/home");
    await page.getByRole("button", { name: "Hesap menüsünü aç" }).click();
    const menu = page.getByRole("dialog", { name: "Hesap menüsü" });

    await expect(menu.getByRole("link", { name: "Giriş yap" })).toBeVisible();
    await expect(menu.getByRole("link", { name: "Hesap oluştur" })).toBeVisible();
    await expect(menu.getByRole("link", { name: "Siparişlerim" })).toHaveCount(0);
    await expect(menu.getByRole("button", { name: "Çıkış yap" })).toHaveCount(0);

    await menu.getByRole("link", { name: "Hesap oluştur" }).click();
    await expect(page).toHaveURL(/\/register/);
    await expect(page.getByRole("heading", { name: "Aramıza katılın" })).toBeVisible();
});

test("girişli menü bugünkü gibi: siparişlerim ve çıkış var, giriş yap yok", async ({ page }) => {
    await mockBackend(page, newState());
    await page.goto("/");
    await expect(page).toHaveURL("/home");
    await page.getByRole("button", { name: "Hesap menüsünü aç" }).click();
    const menu = page.getByRole("dialog", { name: "Hesap menüsü" });

    await expect(menu.getByRole("link", { name: "Siparişlerim" })).toBeVisible();
    await expect(menu.getByRole("button", { name: "Çıkış yap" })).toBeVisible();
    await expect(menu.getByRole("link", { name: "Giriş yap" })).toHaveCount(0);
});

test("misafir sepete ekler: sepet tarayıcıda durur, girişten sonra hesabın sepetiyle birleşir", async ({ page }) => {
    const state = await mockBackend(page, guest());
    state.cart = [{ productId: 1, quantity: 2 }]; // hesabın sunucudaki sepeti
    await page.goto("/product/1");
    await page.getByRole("button", { name: "Sepete ekle" }).click();

    await expect(page).toHaveURL("/product/1");
    await expect(page.locator(".qty-stepper span")).toHaveText("1");
    expect(state.guestRequestsWithToken).toEqual([]);

    await page.getByRole("button", { name: "Hesap menüsünü aç" }).click();
    await page.getByRole("dialog", { name: "Hesap menüsü" }).getByRole("link", { name: "Giriş yap" }).click();
    await login(page);

    await expect(page).toHaveURL("/product/1");
    // Adetler toplanır (stok sınırını sunucu uygular).
    await expect.poll(() => state.cart).toEqual([{ productId: 1, quantity: 3 }]);
    expect(state.unknown).toEqual([]);
});

test("misafir favori denerse giriş sayfasına gider; hemen al ödeme ekranını açar", async ({ page }) => {
    const state = await mockBackend(page, guest());
    await page.goto("/home?q=elma");
    await appleCard(page).getByRole("button", { name: /favorilere ekle/ }).click();
    await expect(page).toHaveURL("/login?next=%2Fhome%3Fq%3Delma");

    await page.goto("/product/2");
    await page.getByRole("button", { name: "Hemen al" }).click();
    await expect(page).toHaveURL("/checkout");
    await expect(page.getByText("Armut × 1")).toBeVisible();
    expect(state.guestRequestsWithToken).toEqual([]);
});

test("misafir hesap oluşturur, girişten sonra kaldığı yere döner", async ({ page }) => {
    const state = await mockBackend(page, guest());
    await page.goto("/login?next=%2Fproduct%2F2");
    await page.getByRole("link", { name: "Hesap oluşturun" }).click();
    await expect(page).toHaveURL("/register?next=%2Fproduct%2F2");

    await page.getByLabel("Kullanıcı adı").fill("yeni_musteri");
    await page.getByLabel("Şifre").fill("Parola-123");
    await page.getByRole("button", { name: /Hesap oluştur/ }).click();

    await expect(page).toHaveURL("/login?next=%2Fproduct%2F2");
    expect(state.registrations).toEqual([{ username: "yeni_musteri" }]);
    await login(page);
    await expect(page).toHaveURL("/product/2");
});

for (const bad of ["//evil.com", "/\\evil.com", "https://evil.com", "evil.com"]) {
    test(`site dışı dönüş adresi reddedilir: ${bad}`, async ({ page }) => {
        await mockBackend(page, guest());
        await page.goto(`/login?next=${encodeURIComponent(bad)}`);
        await login(page);
        await expect(page).toHaveURL("/home");
    });
}

for (const path of ["/cart", "/checkout"]) {
    test(`misafire açık sayfa (misafir alışverişi): ${path}`, async ({ page }) => {
        const state = await mockBackend(page, guest());
        await page.goto(path);
        await expect(page).toHaveURL(path);
        await expect(page.getByRole("heading", { name: "Sepetiniz boş" })).toBeVisible();
        expect(state.guestRequestsWithToken).toEqual([]);
        expect(state.unknown).toEqual([]);
    });
}

for (const path of ["/orders", "/profile", "/favorites", "/admin"]) {
    test(`misafire kapalı sayfa giriş sayfasına gider: ${path}`, async ({ page }) => {
        await mockBackend(page, guest());
        await page.goto(path);
        await expect(page).toHaveURL(`/login?next=${encodeURIComponent(path)}`);
    });
}

test("oturum düşünce giriş sayfasına, girişten sonra aynı sayfaya döner", async ({ page }) => {
    const state = await mockBackend(page, newState({ refreshFails: true }));
    // Tarayıcı girişli sanır, sunucu oturumu tanımaz (yenileme reddedilir, istek kodsuz 403 alır).
    await page.goto("/orders");

    await expect(page).toHaveURL("/login?next=%2Forders");
    await login(page);
    await expect(page).toHaveURL("/orders");
    expect(state.unknown).toEqual([]);
});

test("çıkış yap mağazanın ana sayfasını açar, menü misafir menüsüne döner", async ({ page }) => {
    const state = await mockBackend(page, newState());
    await page.goto("/product/1");
    await page.getByRole("button", { name: "Hesap menüsünü aç" }).click();
    await page.getByRole("dialog", { name: "Hesap menüsü" }).getByRole("button", { name: "Çıkış yap" }).click();

    await expect(page).toHaveURL("/home");
    state.guest = true;
    await page.getByRole("button", { name: "Hesap menüsünü aç" }).click();
    await expect(page.getByRole("dialog", { name: "Hesap menüsü" }).getByRole("link", { name: "Giriş yap" })).toBeVisible();
});

test("yönetim panelinden çıkış mağazanın ana sayfasını açar", async ({ page }) => {
    await mockBackend(page, newState({ role: "ADMIN", username: "yonetici" }));
    await page.goto("/admin/orders");
    await page.getByRole("button", { name: "Çıkış yap" }).click();
    await expect(page).toHaveURL("/home");
});

test("yönetici menüden giriş yapınca (next=/home) yönetim paneline gider", async ({ page }) => {
    await mockBackend(page, newState({ guest: true, role: "ADMIN", username: "yonetici" }));
    await page.goto("/home");
    await page.getByRole("button", { name: "Hesap menüsünü aç" }).click();
    await page.getByRole("dialog", { name: "Hesap menüsü" }).getByRole("link", { name: "Giriş yap" }).click();
    await expect(page).toHaveURL("/login?next=%2Fhome");

    await login(page);
    await expect(page).toHaveURL("/admin");
});

test("yönetici dönüş adresi yokken yönetim paneline, başka geçerli adres varsa oraya gider", async ({ page }) => {
    await mockBackend(page, newState({ guest: true, role: "ADMIN", username: "yonetici" }));
    await page.goto("/login");
    await login(page);
    await expect(page).toHaveURL("/admin");

    await page.goto("/login?next=%2Fproduct%2F2");
    await login(page);
    await expect(page).toHaveURL("/product/2");
});

test("müşteri menüden giriş yapınca (next=/home) mağazada kalır", async ({ page }) => {
    await mockBackend(page, guest());
    await page.goto("/home");
    await page.getByRole("button", { name: "Hesap menüsünü aç" }).click();
    await page.getByRole("dialog", { name: "Hesap menüsü" }).getByRole("link", { name: "Giriş yap" }).click();
    await login(page);
    await expect(page).toHaveURL("/home");
});

test("token süresi dolunca (401 TOKEN_INVALID) yenilenir ve istek tekrarlanır, çıkış yapılmaz", async ({ page }) => {
    const state = await mockBackend(page, newState());
    await page.goto("/home");
    await expect(appleCard(page)).toBeVisible();
    state.tokenExpired = true;

    await page.getByRole("button", { name: "Hesap menüsünü aç" }).click();
    await page.getByRole("link", { name: "Siparişlerim" }).click();
    await expect(page).toHaveURL("/orders");
    await expect(page.getByRole("heading", { name: "Siparişlerim" })).toBeVisible();
    expect(state.tokenExpired).toBe(false);
    expect(state.unknown).toEqual([]);
});

test("token süresi dolmuş ve yenileme olmuyorsa giriş sayfasına kaldığı yerle gider", async ({ page }) => {
    const state = await mockBackend(page, newState());
    await page.goto("/home");
    await expect(appleCard(page)).toBeVisible();
    state.tokenExpired = true;
    state.refreshFails = true;

    await page.getByRole("button", { name: "Hesap menüsünü aç" }).click();
    await page.getByRole("link", { name: "Siparişlerim" }).click();
    await expect(page).toHaveURL("/login?next=%2Forders");
});
