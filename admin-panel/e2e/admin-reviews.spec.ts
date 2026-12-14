import { expect, test, type Page } from "@playwright/test";
import { mockBackend, newState, product, trackConsoleErrors, type MockState } from "./mock-api";
import { storeReview, type MockReview } from "./mock-reviews";

/** Yönetici: /admin/reviews (P18) — süzgeçler, gizle/geri al, yayımla/reddet, kelime listesi, menü rozeti. */

const row = (page: Page, username: string) => page.getByRole("row").filter({ hasText: username });
const actionPaths = (state: MockState) => state.reviews.requests.filter((request) => request.method !== "GET")
    .map((request) => `${request.method} ${request.path}`);
const menuLink = (page: Page) => page.getByRole("navigation", { name: "Yönetim menüsü" }).getByRole("link", { name: /Yorumlar/ });

async function openAdmin(page: Page, reviews: MockReview[], setup: (state: MockState) => void = () => {}, path = "/admin/reviews") {
    const errors = trackConsoleErrors(page);
    const state = newState({ role: "ADMIN", username: "yonetici", products: [product(1, "Elma", 10), product(2, "Armut", 15)] });
    state.reviews.reviews = reviews;
    setup(state);
    await mockBackend(page, state);
    await page.goto(path);
    await expect(page.getByRole("heading", { name: "Yorumlar", level: 1 })).toBeVisible();
    return { state, errors };
}

const sample = (): MockReview[] => [
    storeReview(1, { status: "PUBLISHED", createdAt: "2026-11-20T09:00:00Z" }),
    storeReview(2, { status: "IN_REVIEW", filterReasons: ["LINK", "CONTACT"], text: "www.ornek.com adresine bakın", createdAt: "2026-11-21T09:00:00Z" }),
    storeReview(3, { status: "IN_REVIEW", filterReasons: ["PROFANITY"], createdAt: "2026-11-22T09:00:00Z", rating: 1 }),
    storeReview(4, { status: "HIDDEN", productId: 2, purchaseValid: false, hideNote: "spam", createdAt: "2026-11-23T09:00:00Z" }),
];

test("USER /admin/reviews açamaz, /home'a gider", async ({ page }) => {
    const state = newState();
    await mockBackend(page, state);
    await page.goto("/admin/reviews");
    await expect(page).toHaveURL(/\/home$/);
});

test("liste: gerçek kullanıcı, ürün, puan, düz metin, durum, filtre sebebi ve geçersiz satın alma işareti", async ({ page }) => {
    const evil = "<script>window.__xss = 1</script><b>kalın</b>";
    const { state, errors } = await openAdmin(page, [...sample(), storeReview(5, { text: evil })]);
    await expect(page.getByRole("row")).toHaveCount(6);

    const second = row(page, "kullanici2");
    await expect(second).toContainText("Mehmet Kaya2");
    await expect(second).toContainText("k2@example.com");
    await expect(second).toContainText("Ürün 1");
    await expect(second.getByRole("img", { name: "5 üzerinden 5 puan" })).toBeVisible();
    await expect(second).toContainText("İncelemede");
    await expect(second).toContainText("bağlantı içeriyor");
    await expect(second).toContainText("kişisel iletişim bilgisi içeriyor");
    await expect(row(page, "kullanici3")).toContainText("uygunsuz ifade");
    await expect(row(page, "kullanici4")).toContainText("Admin gizledi");
    // SATIN ALMA ŞARTI KAPALI (2026-12-11): işaret gösterilmez. Şart geri açılırsa: .toContainText(...)
    await expect(row(page, "kullanici4")).not.toContainText("Satın alma geçersiz");
    await expect(row(page, "kullanici4")).toContainText("spam");
    await expect(row(page, "kullanici1")).not.toContainText("Satın alma geçersiz");

    await expect(row(page, "kullanici5")).toContainText(evil);
    await expect(row(page, "kullanici5").locator(".admin-review-text").locator("script, b")).toHaveCount(0);
    expect(await page.evaluate(() => (window as unknown as { __xss?: number }).__xss)).toBeUndefined();
    expect(state.unknown).toEqual([]);
    expect(errors).toEqual([]);
});

test("süzgeçler URL'de ve isteğe gider: durum, ürün, puan, tarih; yenilemede korunur", async ({ page }) => {
    const { state } = await openAdmin(page, sample());
    await page.getByLabel("Durum").selectOption({ label: "İncelemede" });
    await expect(page).toHaveURL(/status=IN_REVIEW/);
    await expect(page.getByRole("row")).toHaveCount(3);

    await page.getByRole("combobox", { name: /^Puan/ }).selectOption({ label: "1 yıldız" });
    await expect(page.getByRole("row")).toHaveCount(2);
    await page.getByLabel("Ürün").selectOption({ label: "Elma" });
    await page.getByLabel("Başlangıç").fill("2026-11-22");
    await page.getByLabel("Bitiş").fill("2026-11-30");
    await expect(page).toHaveURL(/to=2026-11-30/);
    await expect(page.getByRole("row")).toHaveCount(2);

    const last = state.reviews.requests.filter((request) => request.path === "/api/admin/reviews").at(-1)!;
    const query = new URLSearchParams(last.query);
    expect(Object.fromEntries(query)).toMatchObject({ status: "IN_REVIEW", rating: "1", productId: "1", from: "2026-11-22", to: "2026-11-30", page: "0" });

    await page.reload();
    await expect(page.getByLabel("Durum")).toHaveValue("IN_REVIEW");
    await expect(page.getByLabel("Başlangıç")).toHaveValue("2026-11-22");
    await expect(page.getByRole("row")).toHaveCount(2);
});

test("gizle: not zorunlu ve onaylı; gizlenince 'Geri al' ile yayına döner", async ({ page }) => {
    const { state } = await openAdmin(page, sample());
    await row(page, "kullanici1").getByRole("button", { name: "Gizle" }).click();
    const dialog = page.getByRole("dialog", { name: "Yorumu gizle" });
    await dialog.getByRole("button", { name: "Gizle" }).click();
    await expect(dialog.getByRole("alert")).toHaveText("Lütfen gizleme sebebini yazın.");
    expect(actionPaths(state)).toEqual([]);

    await dialog.getByLabel("Gizleme notu").fill("Reklam içeriyor");
    await dialog.getByRole("button", { name: "Gizle" }).click();
    await expect(dialog).toHaveCount(0);
    await expect(row(page, "kullanici1")).toContainText("Admin gizledi");
    expect(actionPaths(state)).toEqual(["POST /api/admin/reviews/1/hide"]);
    expect(state.reviews.requests.find((request) => request.path.endsWith("/hide"))!.body).toEqual({ note: "Reklam içeriyor" });

    await row(page, "kullanici1").getByRole("button", { name: "Geri al" }).click();
    await expect(row(page, "kullanici1")).toContainText("Yayında");
    expect(actionPaths(state)).toEqual(["POST /api/admin/reviews/1/hide", "POST /api/admin/reviews/1/restore"]);
});

test("incelemedeki yorum: Yayımla ve Reddet (sebep seçilir); menü rozeti sayıyı günceller", async ({ page }) => {
    const { state } = await openAdmin(page, sample());
    await expect(menuLink(page)).toContainText("2");

    await row(page, "kullanici2").getByRole("button", { name: "Yayımla" }).click();
    await expect(row(page, "kullanici2")).toContainText("Yayında");
    await expect(menuLink(page)).toContainText("1");

    await row(page, "kullanici3").getByRole("button", { name: "Reddet" }).click();
    const dialog = page.getByRole("dialog", { name: "Yorumu reddet" });
    await expect(dialog.getByRole("checkbox")).toHaveCount(5);
    for (const label of ["bağlantı içeriyor", "kişisel iletişim bilgisi içeriyor", "uygunsuz ifade", "okunması zor biçim", "ürünle ilgisiz"]) {
        await expect(dialog.getByRole("checkbox", { name: label })).toBeVisible();
    }
    await dialog.getByRole("button", { name: "Reddet" }).click();
    await expect(dialog.getByRole("alert")).toHaveText("Lütfen bir ret sebebi seçin.");
    // Birden fazla sebep seçilebilir; seçim sırası değil, sabit liste sırası gider.
    await dialog.getByRole("checkbox", { name: "uygunsuz ifade" }).check();
    await dialog.getByRole("checkbox", { name: "bağlantı içeriyor" }).check();
    await dialog.getByRole("checkbox", { name: "okunması zor biçim" }).check();
    await dialog.getByRole("checkbox", { name: "okunması zor biçim" }).uncheck();
    await dialog.getByRole("button", { name: "Reddet" }).click();
    await expect(row(page, "kullanici3")).toContainText("Reddedildi");
    await expect(row(page, "kullanici3")).toContainText("Ret sebebi: bağlantı içeriyor, uygunsuz ifade");
    // Reddedilen yorum sonradan yayına alınabilir; sebepler kalkar.
    await expect(row(page, "kullanici3").getByRole("button", { name: "Reddet" })).toHaveCount(0);
    await row(page, "kullanici3").getByRole("button", { name: "Yayımla" }).click();
    await expect(row(page, "kullanici3")).toContainText("Yayında");
    await expect(row(page, "kullanici3")).not.toContainText("Ret sebebi");
    expect(state.reviews.requests.find((request) => request.path.endsWith("/reject"))!.body).toEqual({ reasons: ["LINK", "INAPPROPRIATE"], expectedUpdatedAt: "2026-11-30T09:00:00.123456Z" });
    expect(state.reviews.requests.find((request) => request.path.endsWith("/publish"))!.body).toEqual({ expectedUpdatedAt: "2026-11-30T09:00:00.123456Z" });
    await expect(menuLink(page)).not.toContainText(/\d/);
    expect(actionPaths(state)).toEqual(["POST /api/admin/reviews/2/publish", "POST /api/admin/reviews/3/reject", "POST /api/admin/reviews/3/publish"]);
});

test("durum başka yönetici tarafından değiştirildiyse (409) mesaj çıkar ve liste yenilenir; oturum kapanmaz", async ({ page }) => {
    const { state } = await openAdmin(page, sample());
    await expect(row(page, "kullanici2").getByRole("button", { name: "Yayımla" })).toBeVisible();
    state.reviews.reviews[1]!.status = "PUBLISHED";
    await row(page, "kullanici2").getByRole("button", { name: "Yayımla" }).click();
    await expect(page.getByRole("alert")).toHaveText("Bu yorumun durumu değişmiş. Liste yenilendi.");
    await expect(row(page, "kullanici2")).toContainText("Yayında");
    await expect(page).toHaveURL(/\/admin\/reviews/);
});

test("yasaklı kelimeler: listelenir, eklenir, onayla silinir", async ({ page }) => {
    const { state } = await openAdmin(page, [], (mock) => {
        mock.reviews.filterTerms = [{ id: 1, term: "salak", matchType: "WORD", active: true, severe: false, createdAt: "2026-11-01T09:00:00Z" }];
    });
    await page.getByRole("tab", { name: "Yasaklı kelimeler" }).click();
    await expect(page).toHaveURL(/tab=terms/);
    await expect(page.getByRole("row").filter({ hasText: "salak" })).toContainText("Tam kelime");

    await page.getByLabel("Kelime", { exact: true }).fill("aptal");
    await page.getByLabel("Eşleşme").selectOption({ label: "Kelime başı" });
    await page.getByRole("button", { name: "Ekle" }).click();
    await expect(page.getByRole("row").filter({ hasText: "aptal" })).toContainText("Kelime başı");
    expect(state.reviews.requests.find((request) => request.method === "POST")!.body).toEqual({ term: "aptal", matchType: "PREFIX", severe: false });

    await page.getByRole("row").filter({ hasText: "salak" }).getByRole("button", { name: "Sil" }).click();
    await page.getByRole("dialog").getByRole("button", { name: "Sil" }).click();
    await expect(page.getByRole("row").filter({ hasText: "salak" })).toHaveCount(0);
    expect(actionPaths(state)).toEqual(["POST /api/admin/review-filter-terms", "DELETE /api/admin/review-filter-terms/1"]);
});

test("yasaklı kelimeler: kesin küfür işaretiyle eklenir ve işaret değiştirilir", async ({ page }) => {
    const { state } = await openAdmin(page, [], (mock) => {
        mock.reviews.filterTerms = [{ id: 1, term: "salak", matchType: "PREFIX", active: true, severe: false, createdAt: "2026-11-01T09:00:00Z" }];
    });
    await page.getByRole("tab", { name: "Yasaklı kelimeler" }).click();
    await expect(page.getByRole("row").filter({ hasText: "salak" })).toContainText("İncelemeye düşer");

    await page.getByLabel("Kelime", { exact: true }).fill("orospu");
    await page.getByLabel("Kesin küfür (sorulmadan reddet)").check();
    await page.getByRole("button", { name: "Ekle" }).click();
    await expect(page.getByRole("row").filter({ hasText: "orospu" })).toContainText("Sorulmadan reddedilir");
    expect(state.reviews.requests.find((request) => request.method === "POST")!.body).toEqual({ term: "orospu", matchType: "WORD", severe: true });
    await expect(page.getByLabel("Kesin küfür (sorulmadan reddet)")).not.toBeChecked();

    await page.getByRole("row").filter({ hasText: "salak" }).getByRole("button", { name: "Kesin küfür yap" }).click();
    await expect(page.getByRole("row").filter({ hasText: "salak" })).toContainText("Sorulmadan reddedilir");
    await page.getByRole("row").filter({ hasText: "salak" }).getByRole("button", { name: "İncelemeye gönder" }).click();
    await expect(page.getByRole("row").filter({ hasText: "salak" })).toContainText("İncelemeye düşer");
    expect(state.reviews.requests.filter((request) => request.method === "PATCH").map((request) => request.body))
        .toEqual([{ severe: true }, { severe: false }]);
});

test("menüde 'Yorumlar' öğesi ve bekleyen yorum rozeti diğer yönetici sayfalarında da görünür", async ({ page }) => {
    const { state } = await openAdmin(page, sample(), () => {}, "/admin/reviews");
    await page.goto("/admin");
    await expect(menuLink(page)).toContainText("2");
    await menuLink(page).click();
    await expect(page).toHaveURL(/\/admin\/reviews/);
    expect(state.unknown.filter((item) => item.includes("review"))).toEqual([]);
});
