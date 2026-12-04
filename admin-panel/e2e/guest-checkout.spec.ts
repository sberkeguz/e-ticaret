import { expect, test, type Page } from "@playwright/test";
import { guestToken, mockBackend, newState, order, trackConsoleErrors } from "./mock-api";

/** Misafir alışverişi: hesapsız sepet, ödeme, gizli takip bağlantısı, tekrar ödeme ve iptal. */

const guest = () => newState({ guest: true });

async function fillDelivery(page: Page) {
    await page.getByLabel("Ad", { exact: true }).fill("Misafir");
    await page.getByLabel("Soyad").fill("Alıcı");
    await page.getByLabel("Telefon").fill("05551234567");
    await page.getByLabel("E-posta").fill("Misafir@Example.com");
    await page.getByLabel("T.C. kimlik numarası").fill("11111111110");
    // Etiket seçeneklerin metnini de içerdiği için il/ilçe/mahalle sırayla seçilir.
    const selects = page.locator("fieldset.checkout-delivery-fields select");
    await expect(selects.nth(0).locator("option", { hasText: "İstanbul" })).toHaveCount(1);
    await selects.nth(0).selectOption({ label: "İstanbul" });
    // Liste dış servisten yüklenir: seçmeden önce seçeneğin gelmesi beklenir.
    await expect(selects.nth(1).locator("option", { hasText: "Kadıköy" })).toHaveCount(1);
    await selects.nth(1).selectOption({ label: "Kadıköy" });
    await expect(selects.nth(2).locator("option", { hasText: "Moda" })).toHaveCount(1);
    await selects.nth(2).selectOption({ label: "Moda" });
    await page.getByLabel("Açık adres").fill("Test sok. 1");
}

async function fillCard(page: Page) {
    await page.getByLabel("Kart üzerindeki isim").fill("Misafir Alici");
    await page.getByLabel("Kart numarası").fill("5528790000000008");
    await page.getByLabel("Ay").selectOption("12");
    await page.getByLabel("Yıl").selectOption(String(new Date().getFullYear() + 2));
    await page.getByLabel("CVC").fill("123");
}

test("misafir hesapsız satın alır: takip bağlantısı verilir, sepet boşalır", async ({ page }) => {
    const errors = trackConsoleErrors(page);
    const state = await mockBackend(page, guest());
    state.statusAnswers = [{ result: "success" }];
    await page.goto("/product/1");
    await page.getByRole("button", { name: "Sepete ekle" }).click();
    await page.goto("/cart");
    await page.getByRole("button", { name: "Satın al" }).click();

    await expect(page).toHaveURL("/checkout");
    await expect(page.getByText("Elma × 1")).toBeVisible();
    await fillDelivery(page);
    await fillCard(page);
    await page.getByRole("button", { name: /öde$/ }).click();

    await expect(page).toHaveURL(/\/track\/100\?payment=success#t=/);
    await expect(page.getByText("Ödemeniz onaylandı, siparişiniz hazırlanıyor.")).toBeVisible();
    await expect(page.getByRole("heading", { name: "Sipariş numaranız: #100" })).toBeVisible();
    expect(new URL(page.url()).hash).toBe(`#t=${guestToken(100)}`);

    expect(state.payments).toHaveLength(1);
    expect(state.payments[0]!.path).toBe("/api/guest/checkout");
    expect(state.payments[0]!.body).toMatchObject({ email: "Misafir@Example.com", items: [{ productId: 1, quantity: 1 }] });
    expect(await page.evaluate(() => localStorage.getItem("cart"))).toBe("[]");

    // Menüden tekrar açılabilir.
    await page.getByRole("button", { name: "Hesap menüsünü aç" }).click();
    await expect(page.getByRole("dialog", { name: "Hesap menüsü" }).getByRole("link", { name: "Siparişim #100" })).toBeVisible();

    expect(state.guestRequestsWithToken).toEqual([]);
    expect(state.unknown).toEqual([]);
    expect(errors).toEqual([]);
});

test("misafir takip sayfası: anahtarsız/yanlış anahtarla açılmaz", async ({ page }) => {
    const state = await mockBackend(page, guest());
    state.orders = [order(100, { username: null, guestEmail: "m@example.com" })];
    state.guestTokens[100] = guestToken(100);

    await page.goto("/track/100");
    await expect(page.getByText(/Sipariş bağlantısı geçersiz/)).toBeVisible();

    await page.goto(`/track/100#t=${"A".repeat(43)}`);
    await expect(page.getByText(/Sipariş bulunamadı/)).toBeVisible();
    expect(state.unknown).toEqual([]);
});

test("misafir bekleyen siparişini takip sayfasından öder veya iptal eder", async ({ page }) => {
    const state = await mockBackend(page, guest());
    state.orders = [order(100, { username: null, guestEmail: "m@example.com" })];
    state.guestTokens[100] = guestToken(100);
    state.statusAnswers = [{ result: "success" }];

    await page.goto(`/track/100#t=${guestToken(100)}`);
    await expect(page.getByText("Ödeme bekliyor")).toBeVisible();
    await page.getByRole("button", { name: "Ödemeyi yap" }).click();

    await expect(page).toHaveURL(`/checkout?order=100#t=${guestToken(100)}`);
    await expect(page.getByRole("heading", { name: "Siparişi öde" })).toBeVisible();
    await expect(page.getByText("Elma × 2")).toBeVisible();
    await page.getByLabel("E-posta").fill("m@example.com");
    await page.getByLabel("T.C. kimlik numarası").fill("11111111110");
    await fillCard(page);
    await page.getByRole("button", { name: /öde$/ }).click();

    await expect(page).toHaveURL(/\/track\/100\?payment=success#t=/);
    expect(state.payments.map((item) => item.path)).toEqual(["/api/guest/orders/100/pay"]);

    // İptal (yeni bekleyen sipariş): anahtar adreste kalır.
    state.orders = [order(101, { username: null, guestEmail: "m@example.com" })];
    state.guestTokens[101] = guestToken(101);
    await page.goto(`/track/101#t=${guestToken(101)}`);
    page.once("dialog", (dialog) => void dialog.accept());
    await page.getByRole("button", { name: "Siparişi iptal et" }).click();
    await expect(page.getByText("Sipariş iptal edildi, ayrılan stok serbest bırakıldı.")).toBeVisible();
    expect(state.cancelled).toEqual([101]);
    expect(new URL(page.url()).hash).toBe(`#t=${guestToken(101)}`);

    expect(state.guestRequestsWithToken).toEqual([]);
    expect(state.unknown).toEqual([]);
});

test("misafir: bağlantı koparsa tekrar denemede aynı istek anahtarı gider (çift sipariş/çekim olmaz)", async ({ page }) => {
    const state = await mockBackend(page, guest());
    state.statusAnswers = [{ result: "success" }];
    const keys: string[] = [];
    let dropFirst = true;
    await page.route("**/api/guest/checkout", async (route) => {
        keys.push(route.request().headers()["idempotency-key"] ?? "");
        if (dropFirst) {
            dropFirst = false;
            return route.abort("connectionreset");
        }
        return route.fallback();
    });
    await page.goto("/product/1");
    await page.getByRole("button", { name: "Sepete ekle" }).click();
    await page.goto("/checkout");
    await fillDelivery(page);
    await fillCard(page);
    await page.getByRole("button", { name: /öde$/ }).click();
    await expect(page.getByText(/Bağlantı kesildi/)).toBeVisible();

    // Sayfa yenilense de anahtar bu sekmede korunur.
    await page.reload();
    await fillDelivery(page);
    await fillCard(page);
    await page.getByRole("button", { name: /öde$/ }).click();
    await expect(page).toHaveURL(/\/track\/100\?payment=success#t=/);

    expect(keys).toHaveLength(2);
    expect(keys[1]).toBe(keys[0]);
    expect(await page.evaluate(() => sessionStorage.getItem("guest-checkout-key"))).not.toBe(keys[0]);
    expect(state.unknown).toEqual([]);
});
