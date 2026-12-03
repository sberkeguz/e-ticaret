import { expect, test, type Page } from "@playwright/test";
import { mockBackend, newState, trackConsoleErrors, type MockState } from "./mock-api";
import { storeReview, type MockReview } from "./mock-reviews";

/** Ürün sayfasındaki değerlendirmeler, okuma tarafı (P15): özet, liste, sıralama, sayfalama, faydalı oyu. */

const section = (page: Page) => page.getByRole("region", { name: "Değerlendirmeler" });
const cards = (page: Page) => section(page).getByRole("list", { name: "Yorumlar" }).getByRole("listitem");

async function openProduct(page: Page, reviews: MockReview[], setup: (state: MockState) => void = () => {}, path = "/product/1") {
    const errors = trackConsoleErrors(page);
    const state = newState();
    state.reviews.reviews = reviews;
    setup(state);
    await mockBackend(page, state);
    await page.goto(path);
    await expect(page.getByRole("heading", { name: "Elma" })).toBeVisible();
    return { state, errors };
}

/** 4 yıldızlı (metinsiz) + 4 metinli yorum: ortalama 4,8, 5 değerlendirme, 4 yorum. */
const fiveRatings = (): MockReview[] => [
    storeReview(1, { rating: 5, createdAt: "2026-11-10T09:00:00Z", helpfulCount: 1 }),
    storeReview(2, { rating: 5, createdAt: "2026-11-11T09:00:00Z", helpfulCount: 7 }),
    storeReview(3, { rating: 4, createdAt: "2026-11-12T09:00:00Z" }),
    storeReview(4, { rating: 5, createdAt: "2026-11-13T09:00:00Z" }),
    storeReview(5, { rating: 5, text: null, createdAt: "2026-11-14T09:00:00Z" }),
];

test("özet satırı: '4,8 ★ · 5 Değerlendirme · 4 Yorum', 5'ten 1'e dağılım, listede yalnızca metinli yorumlar", async ({ page }) => {
    const { state, errors } = await openProduct(page, fiveRatings());

    await expect(page.locator(".product-detail")).toContainText("4,8 ★ · 5 Değerlendirme · 4 Yorum");
    await expect(section(page)).toContainText("4,8 ★ · 5 Değerlendirme · 4 Yorum");
    const bars = section(page).getByRole("button", { name: /yıldız, \d+ değerlendirme/ });
    await expect(bars).toHaveText([/5 ★\s*4/, /4 ★\s*1/, /3 ★\s*0/, /2 ★\s*0/, /1 ★\s*0/]);
    await expect(cards(page)).toHaveCount(4);
    // Kart: isim, yıldız, tarih, rozet, metin, faydalı düğmesi. En yeni önce.
    const first = cards(page).first();
    await expect(first).toContainText("M**** 4");
    await expect(first.getByRole("img", { name: "5 üzerinden 5 puan" })).toBeVisible();
    await expect(first).toContainText("13 Kasım 2026");
    await expect(first).toContainText("Satın aldı");
    await expect(first).toContainText("Yorum 4: gayet güzel bir ürün.");
    await expect(first.getByRole("button", { name: "Faydalı (0)" })).toBeVisible();
    await expect(page.getByText("null")).toHaveCount(0);
    expect(state.unknown).toEqual([]);
    expect(errors).toEqual([]);
});

test("hiç değerlendirme yoksa 'Henüz değerlendirme yok'", async ({ page }) => {
    const { errors } = await openProduct(page, []);
    await expect(page.locator(".product-detail")).toContainText("Henüz değerlendirme yok");
    await expect(section(page)).toContainText("Henüz değerlendirme yok");
    await expect(cards(page)).toHaveCount(0);
    expect(errors).toEqual([]);
});

test("düzenlenen yorumda 'Düzenlendi', satın alması geçersiz olanda rozet yok", async ({ page }) => {
    await openProduct(page, [storeReview(1, { edited: true, verifiedPurchase: false })]);
    await expect(cards(page).first()).toContainText("Düzenlendi");
    await expect(cards(page).first()).not.toContainText("Satın aldı");
});

test("sıralama URL'de: yenileme ve geri tuşunda korunur, eşitlikte yeni olan önce", async ({ page }) => {
    const { state } = await openProduct(page, fiveRatings());
    const sort = section(page).getByLabel("Sırala");
    await expect(sort).toHaveValue("newest");

    await sort.selectOption({ label: "En düşük" });
    await expect(page).toHaveURL(/[?&]sort=lowest/);
    await expect(cards(page).first()).toContainText("Yorum 3");
    expect(state.reviews.requests.some((request) => request.query.includes("sort=lowest"))).toBe(true);

    await sort.selectOption({ label: "En faydalı" });
    await expect(cards(page).first()).toContainText("Yorum 2");

    await page.reload();
    await expect(section(page).getByLabel("Sırala")).toHaveValue("helpful");
    await expect(cards(page).first()).toContainText("Yorum 2");

    await page.getByRole("link", { name: "e-ticaret_sitesi" }).click();
    await expect(page).toHaveURL(/\/home/);
    await page.goBack();
    await expect(section(page).getByLabel("Sırala")).toHaveValue("helpful");
    await expect(cards(page).first()).toContainText("Yorum 2");
});

test("dağılım çubuğuna tıklayınca liste o yıldıza süzülür, tekrar tıklayınca süzgeç kalkar", async ({ page }) => {
    await openProduct(page, fiveRatings());
    const fourStars = section(page).getByRole("button", { name: "4 yıldız, 1 değerlendirme" });
    await fourStars.click();
    await expect(page).toHaveURL(/[?&]star=4/);
    await expect(fourStars).toHaveAttribute("aria-pressed", "true");
    await expect(cards(page)).toHaveCount(1);
    await expect(cards(page).first()).toContainText("Yorum 3");

    await fourStars.click();
    await expect(page).not.toHaveURL(/star=/);
    await expect(cards(page)).toHaveCount(4);
});

test("sayfa başına 10 yorum, 'Daha fazla göster' tekrarsız ve atlamasız devam eder", async ({ page }) => {
    const many = Array.from({ length: 23 }, (_, index) => storeReview(index + 1));
    const { state } = await openProduct(page, many);
    await expect(cards(page)).toHaveCount(10);
    const more = section(page).getByRole("button", { name: "Daha fazla göster" });
    await more.click();
    await expect(cards(page)).toHaveCount(20);
    await more.click();
    await expect(cards(page)).toHaveCount(23);
    await expect(more).toHaveCount(0);

    const texts = await cards(page).locator(".review-text").allTextContents();
    expect(new Set(texts).size).toBe(23);
    expect(state.reviews.requests.filter((request) => request.query.includes("cursor=c10"))).toHaveLength(1);
});

test("faydalı oyu: verilir, '✓' ile işaretlenir, tekrar basınca geri alınır; yenilemede korunur", async ({ page }) => {
    const { state, errors } = await openProduct(page, [storeReview(1, { helpfulCount: 12 })]);
    const card = cards(page).first();
    await card.getByRole("button", { name: "Faydalı (12)" }).click();
    const voted = card.getByRole("button", { name: "Faydalı buldun ✓ (13)" });
    await expect(voted).toHaveAttribute("aria-pressed", "true");
    expect(state.reviews.requests.filter((request) => request.path === "/api/reviews/1/vote").map((request) => request.method)).toEqual(["PUT"]);

    await page.reload();
    await expect(cards(page).first().getByRole("button", { name: "Faydalı buldun ✓ (13)" })).toBeVisible();

    await cards(page).first().getByRole("button", { name: "Faydalı buldun ✓ (13)" }).click();
    await expect(cards(page).first().getByRole("button", { name: "Faydalı (12)" })).toHaveAttribute("aria-pressed", "false");
    expect(state.reviews.requests.filter((request) => request.path === "/api/reviews/1/vote").map((request) => request.method)).toEqual(["PUT", "DELETE"]);
    expect(errors).toEqual([]);
});

test("oy hızı aşılırsa Türkçe mesaj, oturum kapanmaz", async ({ page }) => {
    const { state } = await openProduct(page, [storeReview(1, { helpfulCount: 2 })]);
    state.reviews.planned.push({
        key: "PUT /api/reviews/1/vote",
        answer: { status: 429, body: { status: 429, code: "RATE_LIMITED", message: "Too many" } },
    });
    await cards(page).first().getByRole("button", { name: "Faydalı (2)" }).click();
    await expect(cards(page).first()).toContainText("Çok fazla işlem yaptınız, lütfen biraz bekleyin.");
    await expect(cards(page).first().getByRole("button", { name: "Faydalı (2)" })).toBeVisible();
    await expect(page).toHaveURL(/\/product\/1/);
});

test("oturum başka sekmede kapanınca: oy düğmesi 'Oy vermek için giriş yapmalısınız.' der, form yerine giriş bağlantısı çıkar", async ({ page, context }) => {
    const { state } = await openProduct(page, [storeReview(1, { helpfulCount: 3 })], (mock) => { mock.reviews.eligibility[1] = "CAN_REVIEW"; });
    await expect(section(page).getByRole("form", { name: "Değerlendirme formu" })).toBeVisible();

    // Aynı tarayıcıda ikinci sekme oturumu kapatır (misafir durumu: isLoggedIn() false).
    const other = await context.newPage();
    await other.route((url) => url.pathname.startsWith("/api/"), (route) => route.fulfill({ status: 401, body: "" }));
    await other.goto("/login");
    await other.evaluate(() => { localStorage.removeItem("username"); localStorage.removeItem("role"); });
    await other.close();

    const login = section(page).getByRole("link", { name: "Değerlendirme yazmak için giriş yapın" });
    await expect(login).toHaveAttribute("href", `/login?next=${encodeURIComponent("/product/1#reviews")}`);
    await expect(section(page).getByRole("form", { name: "Değerlendirme formu" })).toHaveCount(0);

    await cards(page).first().getByRole("button", { name: "Faydalı (3)" }).click();
    await expect(cards(page).first()).toContainText("Oy vermek için giriş yapmalısınız.");
    expect(state.reviews.requests.filter((request) => request.path.endsWith("/vote"))).toEqual([]);
});

test("kendi yorumu en üstte 'Sizin değerlendirmeniz' başlığıyla; oy düğmesi pasif, listede tekrar etmez", async ({ page }) => {
    await openProduct(page, [storeReview(1), storeReview(2, { mine: true, helpfulCount: 4, displayName: "A*** Y*****" })]);
    const own = section(page).getByRole("region", { name: "Sizin değerlendirmeniz" });
    await expect(own).toContainText("A*** Y*****");
    await expect(own).toContainText("Yayında");
    const button = own.getByRole("button", { name: "Faydalı (4)" });
    await expect(button).toBeDisabled();
    await expect(own).toContainText("Kendi değerlendirmenize oy veremezsiniz.");
    await expect(cards(page)).toHaveCount(1);
    await expect(cards(page).first()).toContainText("Yorum 1");
});

test("yorumdaki HTML/script düz metin olarak görünür, çalışmaz", async ({ page }) => {
    const evil = "<script>window.__xss = 1</script><img src=x onerror=\"window.__xss = 2\"><b>kalın</b>";
    const { errors } = await openProduct(page, [storeReview(1, { text: evil, displayName: "<i>isim</i>" })]);
    await expect(cards(page).first()).toContainText(evil);
    await expect(cards(page).first()).toContainText("<i>isim</i>");
    await expect(cards(page).first().locator("script, img, b, i")).toHaveCount(0);
    expect(await page.evaluate(() => (window as unknown as { __xss?: number }).__xss)).toBeUndefined();
    expect(errors).toEqual([]);
});

test("değerlendirmeler yüklenemezse mesaj ve 'Tekrar dene'; sayfanın geri kalanı çalışır", async ({ page }) => {
    await openProduct(page, fiveRatings(), (mock) => {
        mock.reviews.planned.push({ key: "GET /api/products/1/reviews/summary", answer: { status: 500, body: "<html>Internal Server Error</html>" } });
        mock.reviews.planned.push({ key: "GET /api/products/1/reviews", answer: "abort" });
    });
    await expect(section(page).getByRole("alert")).toHaveText("Değerlendirmeler şu anda yüklenemedi. Tekrar dene");
    await expect(page.getByText("Internal Server Error")).toHaveCount(0);
    // Sayfanın geri kalanı çalışır: sepete ekleme düğmesi kullanılabilir.
    await expect(page.getByRole("button", { name: "Sepete ekle" })).toBeEnabled();
    await expect(page).toHaveURL(/\/product\/1/);

    await section(page).getByRole("button", { name: "Tekrar dene" }).click();
    await expect(section(page)).toContainText("4,8 ★ · 5 Değerlendirme · 4 Yorum");
    await expect(cards(page)).toHaveCount(4);
});

test("375 px: yatay kaydırma yok, değerlendirme bölümündeki dokunma alanları en az 44 px", async ({ page }) => {
    await page.setViewportSize({ width: 375, height: 800 });
    const long = "çokuzunkelime".repeat(40);
    await openProduct(page, [storeReview(1, { text: long, helpfulCount: 3 }), storeReview(2, { mine: true }), ...fiveRatings().slice(2)],
        (mock) => { mock.reviews.eligibility[1] = "CAN_REVIEW"; });
    await expect(cards(page).first()).toBeVisible();
    const width = await page.evaluate(() => document.documentElement.scrollWidth);
    expect(width).toBeLessThanOrEqual(375);

    const targets = section(page).locator("button:visible, select:visible, a:visible");
    const count = await targets.count();
    expect(count).toBeGreaterThan(5);
    for (let index = 0; index < count; index += 1) {
        const box = await targets.nth(index).boundingBox();
        expect(box, `öğe ${index}`).not.toBeNull();
        expect(box!.height, `öğe ${index} yüksekliği`).toBeGreaterThanOrEqual(44);
        expect(box!.width, `öğe ${index} genişliği`).toBeGreaterThanOrEqual(44);
    }
});
