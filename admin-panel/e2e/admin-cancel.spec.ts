import { expect, test, type Page } from "@playwright/test";
import type { AdminOrderResponse } from "../src/types/api";
import { adminOrder, mockBackend, newState, trackConsoleErrors, type MockAnswer, type MockState } from "./mock-api";

/**
 * Yönetici sipariş listesinde "İptal edildi" seçimi: tarayıcının onay kutusu yerine uygulamanın
 * onay penceresi (ConfirmDialog). Backend sahte (mock-api.ts).
 */

const row = (page: Page, id: number) =>
    page.getByRole("row").filter({ has: page.getByRole("cell", { name: `#${id}`, exact: true }) });
const statusSelect = (page: Page, id: number) => row(page, id).getByRole("combobox");
const dialog = (page: Page) => page.getByRole("dialog");
const confirmButton = (page: Page) => dialog(page).getByRole("button", { name: "Evet, iptal et" });
const cancelButton = (page: Page) => dialog(page).getByRole("button", { name: "Vazgeç" });

async function openAdminOrders(page: Page, orders: AdminOrderResponse[], extra: Partial<MockState> = {}) {
    const errors = trackConsoleErrors(page);
    // Tarayıcının kendi onay kutusu hiç açılmamalı: açılırsa test hata listesine düşer.
    page.on("dialog", (native) => { errors.push(`tarayıcı kutusu açıldı: ${native.message()}`); void native.dismiss(); });
    const state = await mockBackend(page, newState({ username: "admin", role: "ADMIN", adminOrders: orders, ...extra }));
    await page.goto("/admin/orders");
    await expect(row(page, orders[0]!.id)).toBeVisible();
    return { state, errors };
}

function deferred() {
    let release: (value: MockAnswer) => void = () => {};
    const gate = new Promise<MockAnswer>((resolve) => { release = resolve; });
    return { gate, release };
}

test("İ1: İptal seçilince uygulamanın onay penceresi açılır; ilk odak Vazgeç, metin iadeyi doğru anlatır", async ({ page }) => {
    const { state, errors } = await openAdminOrders(page, [adminOrder(1)]);

    await statusSelect(page, 1).selectOption("CANCELLED");
    await expect(dialog(page)).toBeVisible();
    await expect(dialog(page).getByRole("heading", { name: "Siparişi iptal et" })).toBeVisible();
    await expect(cancelButton(page)).toBeFocused();
    await expect(dialog(page).getByText(/^#1 numaralı sipariş iptal edilecek\. Ayrılan ürünler stoğa geri döner\. Ödemesi alındıysa .+ iyzico üzerinden müşteriye iade edilir\. Bu işlem geri alınamaz\.$/)).toBeVisible();
    expect(state.statusPatches).toEqual([]);
    expect(errors).toEqual([]);
});

test("İ2: Vazgeç, Esc ve dışarı tıklama istek göndermez; kutu eski değerine döner", async ({ page }) => {
    const { state, errors } = await openAdminOrders(page, [adminOrder(1)]);

    await statusSelect(page, 1).selectOption("CANCELLED");
    await cancelButton(page).click();
    await expect(dialog(page)).toBeHidden();
    await expect(statusSelect(page, 1)).toHaveValue("PREPARING");

    await statusSelect(page, 1).selectOption("CANCELLED");
    await expect(dialog(page)).toBeVisible();
    await page.keyboard.press("Escape");
    await expect(dialog(page)).toBeHidden();
    await expect(statusSelect(page, 1)).toHaveValue("PREPARING");

    await statusSelect(page, 1).selectOption("CANCELLED");
    await expect(dialog(page)).toBeVisible();
    await page.mouse.click(5, 5); // karartılmış alan
    await expect(dialog(page)).toBeHidden();
    await expect(statusSelect(page, 1)).toHaveValue("PREPARING");

    expect(state.statusPatches).toEqual([]);
    expect(errors).toEqual([]);
});

test("İ3: onay tek PATCH gönderir; istek sürerken pencere kilitli ve kapanmaz, cevapla satır iptal olur", async ({ page }) => {
    const { gate, release } = deferred();
    const base = adminOrder(1);
    const { state, errors } = await openAdminOrders(page, [base], { statusPatchAnswers: [{ gate }] });

    await statusSelect(page, 1).selectOption("CANCELLED");
    await confirmButton(page).click();
    const busy = dialog(page).getByRole("button", { name: "İptal ediliyor…" });
    await expect(busy).toBeDisabled();
    await expect(cancelButton(page)).toBeDisabled();
    await page.keyboard.press("Escape");
    await page.mouse.click(5, 5);
    await expect(dialog(page)).toBeVisible();

    release({ status: 200, body: { ...base, status: "CANCELLED" } });
    await expect(dialog(page)).toBeHidden();
    await expect(statusSelect(page, 1)).toHaveValue("CANCELLED");
    await expect(statusSelect(page, 1)).toBeDisabled();
    expect(state.statusPatches).toEqual([{ id: 1, status: "CANCELLED" }]);
    expect(errors).toEqual([]);
});

test("İ4: onay düğmesine çift tık tek istek gönderir", async ({ page }) => {
    const { state, errors } = await openAdminOrders(page, [adminOrder(1)]);

    await statusSelect(page, 1).selectOption("CANCELLED");
    await confirmButton(page).dblclick();
    await expect(statusSelect(page, 1)).toHaveValue("CANCELLED");
    await page.waitForTimeout(300);
    expect(state.statusPatches).toEqual([{ id: 1, status: "CANCELLED" }]);
    expect(errors).toEqual([]);
});

test("İ5: 409 cevabında pencere kapanır, hata bantta görünür, kutu eski değerine döner", async ({ page }) => {
    const { state, errors } = await openAdminOrders(page, [adminOrder(1)], {
        statusPatchAnswers: [{ status: 409, body: { status: 409, code: "ORDER_HAS_SHIPMENT", message: "Bu siparişin kargo kaydı var, durum kargo firmasından güncellenir." } }],
    });

    await statusSelect(page, 1).selectOption("CANCELLED");
    await confirmButton(page).click();
    await expect(dialog(page)).toBeHidden();
    await expect(page.getByRole("alert")).toHaveText("#1: Bu siparişin kargo kaydı var, durum kargo firmasından güncellenir.");
    await expect(statusSelect(page, 1)).toHaveValue("PREPARING");
    await expect(statusSelect(page, 1)).toBeEnabled();
    expect(state.statusPatches).toEqual([{ id: 1, status: "CANCELLED" }]);
    expect(errors).toEqual([]);
});

test("İ6: başka satırın durum isteği önce biterse iptal penceresi kilitli kalır", async ({ page }) => {
    const first = deferred();
    const second = deferred();
    const a = adminOrder(1, { status: "PAYMENT_PENDING" });
    const b = adminOrder(2);
    const { state, errors } = await openAdminOrders(page, [a, b], { statusPatchAnswers: [{ gate: first.gate }, { gate: second.gate }] });

    await statusSelect(page, 1).selectOption("PREPARING"); // A'nın isteği bekliyor
    await statusSelect(page, 2).selectOption("CANCELLED");
    await confirmButton(page).click();
    const busy = dialog(page).getByRole("button", { name: "İptal ediliyor…" });
    await expect(busy).toBeDisabled();

    first.release({ status: 200, body: { ...a, status: "PREPARING" } });
    await expect(statusSelect(page, 1)).toHaveValue("PREPARING");
    await expect(busy).toBeDisabled();
    await expect(cancelButton(page)).toBeDisabled();
    await page.keyboard.press("Escape");
    await expect(dialog(page)).toBeVisible();

    second.release({ status: 200, body: { ...b, status: "CANCELLED" } });
    await expect(dialog(page)).toBeHidden();
    await expect(statusSelect(page, 2)).toHaveValue("CANCELLED");
    expect(state.statusPatches).toEqual([{ id: 1, status: "PREPARING" }, { id: 2, status: "CANCELLED" }]);
    expect(errors).toEqual([]);
});
