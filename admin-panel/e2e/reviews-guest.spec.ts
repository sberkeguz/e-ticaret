import { expect, test, type Page } from "@playwright/test";
import { mockBackend, newState, trackConsoleErrors } from "./mock-api";
import { storeReview } from "./mock-reviews";

/**
 * Misafir mağaza + değerlendirmeler: giriş yapmadan ürün sayfası doğrudan açılınca yorumlar okunur,
 * girişli işlemler (oy, yorum yazma) giriş ister; girişten sonra aynı ürünün değerlendirmelerine dönülür.
 */

const section = (page: Page) => page.getByRole("region", { name: "Değerlendirmeler" });
const cards = (page: Page) => section(page).getByRole("list", { name: "Yorumlar" }).getByRole("listitem");

test("misafir /product/:id'yi doğrudan açar: özet ve liste görünür, oy giriş ister, yazma alanında giriş bağlantısı var", async ({ page }) => {
    const errors = trackConsoleErrors(page);
    const state = newState({ guest: true });
    state.reviews.eligibility[1] = "CAN_REVIEW";
    state.reviews.reviews = [
        storeReview(1, { rating: 5, helpfulCount: 3, createdAt: "2026-11-10T09:00:00Z" }),
        storeReview(2, { rating: 4, createdAt: "2026-11-11T09:00:00Z" }),
    ];
    await mockBackend(page, state);

    await page.goto("/product/1");
    await expect(page.getByRole("heading", { level: 1, name: "Elma" })).toBeVisible();

    // Özet satırı (ürün bilgisinin yanında) ve bölümdeki özet + liste misafire de görünür.
    await expect(page.locator(".product-detail")).toContainText("4,5 ★ · 2 Değerlendirme · 2 Yorum");
    await expect(section(page)).toContainText("4,5 ★ · 2 Değerlendirme · 2 Yorum");
    await expect(cards(page)).toHaveCount(2);

    // Faydalı oyu: misafirde istek atılmaz, giriş yapması söylenir.
    const voteCard = cards(page).filter({ hasText: "M**** 1" });
    await voteCard.getByRole("button", { name: "Faydalı (3)" }).click();
    await expect(voteCard).toContainText("Oy vermek için giriş yapmalısınız.");
    expect(state.reviews.requests.filter((request) => request.path.endsWith("/vote"))).toEqual([]);

    // Yazma alanı: form yok, aynı ürünün değerlendirmelerine dönen giriş bağlantısı var.
    await expect(section(page).getByRole("form", { name: "Değerlendirme formu" })).toHaveCount(0);
    const login = section(page).getByRole("link", { name: "Değerlendirme yazmak için giriş yapın" });
    await expect(login).toHaveAttribute("href", `/login?next=${encodeURIComponent("/product/1#reviews")}`);

    // Misafir hiçbir isteği token'la göndermez; kendi yorumu (/reviews/me, girişli uç) sorulmaz.
    expect(state.guestRequestsWithToken).toEqual([]);
    expect(state.reviews.requests.filter((request) => request.path.endsWith("/reviews/me"))).toEqual([]);

    // Bağlantıdan giriş yapınca aynı ürünün değerlendirmelerine (#reviews dahil) dönülür ve form açılır.
    await login.click();
    await expect(page).toHaveURL(`/login?next=${encodeURIComponent("/product/1#reviews")}`);
    await page.getByLabel("Kullanıcı adı").fill("musteri");
    await page.getByLabel("Şifre").fill("Parola-123");
    await page.getByRole("button", { name: /Giriş yap/ }).click();
    await expect(page).toHaveURL("/product/1#reviews");
    await expect(section(page).getByRole("form", { name: "Değerlendirme formu" })).toBeVisible();

    expect(state.unknown).toEqual([]);
    expect(errors).toEqual([]);
});
