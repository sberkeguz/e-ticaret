import { expect, test, type Page } from "@playwright/test";
import { guestToken, mockBackend, newState, order, trackConsoleErrors, type MockState } from "./mock-api";
import { orderItemId } from "./mock-returns";
import type { ReturnRequestView } from "../src/types/returns";

/** İade talebi: müşteri/misafir sipariş detayından ister, yönetici /admin/returns sayfasında karar verir. */

const delivered = (id = 1) => order(id, {
    status: "DELIVERED",
    items: [{ productId: 1, productName: "Elma", price: 10, quantity: 2 }, { productId: 2, productName: "Armut", price: 15, quantity: 1 }],
    total: 35,
});
const returnsSection = (page: Page) => page.getByRole("region", { name: "İade" });

async function openOrder(page: Page, setup: (state: MockState) => void) {
    const errors = trackConsoleErrors(page);
    const state = newState();
    setup(state);
    await mockBackend(page, state);
    await page.goto("/orders");
    await page.getByRole("button", { name: "Sipariş detayları" }).first().click();
    return { state, errors };
}

test("müşteri teslim edilen siparişte ürün ürün iade talebi açar, talep 'İnceleniyor' görünür", async ({ page }) => {
    const { state, errors } = await openOrder(page, (s) => { s.orders = [delivered()]; });
    const section = returnsSection(page);
    await expect(section).toContainText("Son iade talebi tarihi");
    await section.getByRole("button", { name: "İade talebi oluştur" }).click();

    // Ürün seçmeden ve sebepsiz gönderilmez; backend'e istek gitmez.
    await section.getByRole("button", { name: "Talebi gönder" }).click();
    await expect(section.getByRole("alert")).toContainText("ürünü ve adedini seçin");
    await section.getByLabel("Elma iade adedi").selectOption("1");
    await section.getByRole("button", { name: "Talebi gönder" }).click();
    await expect(section.getByRole("alert")).toContainText("İade sebebini yazın");
    expect(state.returns.posts).toEqual([]);

    await expect(section).toContainText("10,00");
    await section.getByLabel("İade sebebi").fill("Ürün ezik geldi");
    await section.getByRole("button", { name: "Talebi gönder" }).click();

    await expect(section.getByRole("status")).toContainText("İade talebiniz alındı");
    await expect(section).toContainText("İnceleniyor");
    await expect(section).toContainText("Elma × 1");
    expect(state.returns.posts).toEqual([{
        path: "/api/orders/1/returns",
        body: { reason: "Ürün ezik geldi", items: [{ orderItemId: orderItemId(1, 0), quantity: 1 }] },
    }]);

    // Kalan 1 elma ve armut hâlâ iade edilebilir; ikinci talep için seçenekler daralır.
    await section.getByRole("button", { name: "İade talebi oluştur" }).click();
    await expect(section.getByLabel("Elma iade adedi").locator("option")).toHaveCount(2);
    expect(state.unknown).toEqual([]);
    expect(errors).toEqual([]);
});

test("teslim edilmemiş siparişte iade bölümü görünmez", async ({ page }) => {
    const { state, errors } = await openOrder(page, (s) => { s.orders = [order(1, { status: "SHIPPED" })]; });
    await expect(page.getByText("Teslimat adresi")).toBeVisible();
    await expect(returnsSection(page)).toHaveCount(0);
    expect(state.unknown).toEqual([]);
    expect(errors).toEqual([]);
});

test("süresi geçmiş siparişte sebep yazılır, buton yok", async ({ page }) => {
    const { errors } = await openOrder(page, (s) => {
        s.orders = [delivered()];
        s.returns.blocked[1] = "İade süresi (teslimden sonra 14 gün) doldu.";
    });
    await expect(returnsSection(page)).toContainText("14 gün");
    await expect(returnsSection(page).getByRole("button", { name: "İade talebi oluştur" })).toHaveCount(0);
    expect(errors).toEqual([]);
});

test("reddedilen talepte mağazanın notu müşteriye görünür", async ({ page }) => {
    const rejected: ReturnRequestView = {
        id: 7, orderId: 1, status: "REJECTED", reason: "Beğenmedim", amount: 15, adminNote: "Ürün kullanılmış geldi.",
        createdAt: "2026-12-03T10:00:00Z", decidedAt: "2026-12-04T10:00:00Z", refundedAt: null,
        items: [{ orderItemId: orderItemId(1, 1), productId: 2, productName: "Armut", price: 15, quantity: 1 }],
    };
    const { errors } = await openOrder(page, (s) => { s.orders = [delivered()]; s.returns.requests = [rejected]; });
    const section = returnsSection(page);
    await expect(section).toContainText("Reddedildi");
    await expect(section).toContainText("Mağazanın notu: Ürün kullanılmış geldi.");
    // Reddedilen adet yeniden iade edilebilir.
    await expect(section.getByRole("button", { name: "İade talebi oluştur" })).toBeVisible();
    expect(errors).toEqual([]);
});

test("misafir takip sayfasından takip anahtarıyla iade talebi açar", async ({ page }) => {
    const errors = trackConsoleErrors(page);
    const state = await mockBackend(page, newState({ guest: true }));
    state.orders = [{ ...delivered(100), username: null, guestEmail: "m@example.com" }];
    state.guestTokens[100] = guestToken(100);

    await page.goto(`/track/100#t=${guestToken(100)}`);
    await page.getByRole("button", { name: "Sipariş detayları" }).click();
    const section = returnsSection(page);
    await section.getByRole("button", { name: "İade talebi oluştur" }).click();
    await section.getByLabel("Armut iade adedi").selectOption("1");
    await section.getByLabel("İade sebebi").fill("Beden uymadı");
    await section.getByRole("button", { name: "Talebi gönder" }).click();

    await expect(section).toContainText("İnceleniyor");
    expect(state.returns.posts.map((post) => post.path)).toEqual(["/api/guest/orders/100/returns"]);
    expect(state.guestRequestsWithToken).toEqual([]);
    expect(state.unknown).toEqual([]);
    expect(errors).toEqual([]);
});

test("yönetici talebi onaylar, sonra 'Para iade edildi' işaretler; ret için not zorunlu", async ({ page }) => {
    const errors = trackConsoleErrors(page);
    const state = newState({ role: "ADMIN", username: "yonetici" });
    const request = (id: number, name: string): ReturnRequestView => ({
        id, orderId: id, status: "REQUESTED", reason: `${name} sebebi`, amount: 10, adminNote: null,
        createdAt: "2026-12-05T10:00:00Z", decidedAt: null, refundedAt: null,
        items: [{ orderItemId: orderItemId(id, 0), productId: 1, productName: name, price: 10, quantity: 1 }],
    });
    state.returns.requests = [request(1, "Elma"), request(2, "Armut")];
    await mockBackend(page, state);

    await page.goto("/admin/returns");
    await expect(page.getByRole("heading", { name: "İade talepleri", level: 1 })).toBeVisible();
    const menu = page.getByRole("navigation", { name: "Yönetim menüsü" }).getByRole("link", { name: /İadeler/ });
    await expect(menu).toContainText("2");

    const first = page.getByRole("listitem", { name: "İade talebi #1" });
    const second = page.getByRole("listitem", { name: "İade talebi #2" });
    await expect(first).toContainText("Elma sebebi");

    // Notsuz ret engellenir.
    await second.getByRole("button", { name: "Reddet" }).click();
    await expect(page.getByRole("alert")).toContainText("sebep yazın");
    expect(state.returns.posts).toEqual([]);

    await first.getByRole("button", { name: "Onayla" }).click();
    await expect(first).toHaveCount(0);
    await expect(menu).toContainText("1");

    await page.getByLabel("Durum").selectOption("APPROVED");
    const approved = page.getByRole("listitem", { name: "İade talebi #1" });
    await expect(approved).toContainText("Onaylandı");

    // Onay penceresinde vazgeçilirse istek gitmez.
    page.once("dialog", (dialog) => { void dialog.dismiss(); });
    await approved.getByRole("button", { name: "Para iade edildi" }).click();
    expect(state.returns.posts).toHaveLength(1);

    page.once("dialog", (dialog) => { void dialog.accept(); });
    await approved.getByRole("button", { name: "Para iade edildi" }).click();
    await expect(approved).toHaveCount(0);
    expect(state.returns.posts).toEqual([
        { path: "/api/admin/returns/1", body: { action: "APPROVE", note: null } },
        { path: "/api/admin/returns/1", body: { action: "REFUNDED", note: null } },
    ]);
    expect(state.returns.requests[0]?.status).toBe("REFUNDED");
    expect(state.unknown).toEqual([]);
    expect(errors).toEqual([]);
});

test("müşteri /admin/returns açamaz", async ({ page }) => {
    await mockBackend(page, newState());
    await page.goto("/admin/returns");
    await expect(page).toHaveURL(/\/home$/);
});

test("son sayfanın son talebi işlenince yönetici boş sayfada kalmaz", async ({ page }) => {
    const errors = trackConsoleErrors(page);
    const state = newState({ role: "ADMIN", username: "yonetici" });
    state.returns.requests = Array.from({ length: 21 }, (_, index): ReturnRequestView => ({
        id: index + 1, orderId: index + 1, status: "REQUESTED", reason: "Beden uymadı", amount: 10, adminNote: null,
        createdAt: "2026-12-05T10:00:00Z", decidedAt: null, refundedAt: null,
        items: [{ orderItemId: orderItemId(index + 1, 0), productId: 1, productName: "Elma", price: 10, quantity: 1 }],
    }));
    await mockBackend(page, state);
    await page.goto("/admin/returns");
    await page.getByRole("button", { name: "Sonraki" }).click();
    await expect(page.getByText("Sayfa 2 / 2")).toBeVisible();
    await page.getByRole("listitem", { name: "İade talebi #1" }).getByRole("button", { name: "Onayla" }).click();

    await expect(page.getByRole("listitem", { name: /^İade talebi #/ })).toHaveCount(20);
    await expect(page.getByText("Bu durumda iade talebi yok")).toHaveCount(0);
    expect(state.unknown).toEqual([]);
    expect(errors).toEqual([]);
});

test("önceki talebi olan siparişte süre dolunca sebep yine görünür", async ({ page }) => {
    const done: ReturnRequestView = {
        id: 3, orderId: 1, status: "REFUNDED", reason: "Ezik", amount: 10, adminNote: null,
        createdAt: "2026-12-02T10:00:00Z", decidedAt: "2026-12-03T10:00:00Z", refundedAt: "2026-12-04T10:00:00Z",
        items: [{ orderItemId: orderItemId(1, 0), productId: 1, productName: "Elma", price: 10, quantity: 1 }],
    };
    const { errors } = await openOrder(page, (s) => {
        s.orders = [delivered()];
        s.returns.requests = [done];
        s.returns.blocked[1] = "İade süresi (teslimden sonra 14 gün) doldu.";
    });
    await expect(returnsSection(page)).toContainText("Para iade edildi");
    await expect(returnsSection(page)).toContainText("14 gün");
    expect(errors).toEqual([]);
});
