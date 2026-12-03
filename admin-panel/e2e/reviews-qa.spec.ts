import { expect, test, type Page } from "@playwright/test";
import { mockBackend, newState, order, product, trackConsoleErrors, type MockAnswer, type MockState } from "./mock-api";
import { storeReview, type MockReview } from "./mock-reviews";

/**
 * Tester (QA): yorum ön yüzünü (P15–P17) kırma denemeleri. Burada kırmızı kalan her test bir hatayı gösterir
 * (rapor: Tester → Developer). Yeşil olanlar kenar durumları için regresyon testidir.
 */

const section = (page: Page) => page.getByRole("region", { name: "Değerlendirmeler" });
const form = (page: Page) => section(page).getByRole("form", { name: "Değerlendirme formu" });
const own = (page: Page) => section(page).getByRole("region", { name: "Sizin değerlendirmeniz" });
const textarea = (page: Page) => form(page).getByLabel("Yorumunuz (isteğe bağlı)");
const reviewItems = (page: Page) => section(page).getByRole("list", { name: "Yorumlar" }).getByRole("listitem");
const writes = (state: MockState) => state.reviews.requests.filter((request) => request.method !== "GET");

/** Test serbest bırakana kadar bekleyen cevap. */
function gate() {
    let release!: (answer: MockAnswer) => void;
    const promise = new Promise<MockAnswer>((resolve) => { release = resolve; });
    return { promise, release };
}

async function open(page: Page, setup: (state: MockState) => void = () => {}, reviews: MockReview[] = [], path = "/product/1") {
    const errors = trackConsoleErrors(page);
    const state = newState();
    state.reviews.reviews = reviews;
    setup(state);
    await mockBackend(page, state);
    return { state, errors, goto: () => page.goto(path) };
}

/** Elma (1) ve Armut (2) aynı kategoride: Elma sayfasının altında "Benzer ürünler"de Armut bağlantısı çıkar. */
async function withSimilarProducts(page: Page, state: MockState) {
    state.products = [{ ...product(1, "Elma", 10), categoryIds: [10] }, { ...product(2, "Armut", 15), categoryIds: [10] }];
    await page.route("**/api/user/categories", (route) => route.fulfill({
        status: 200, contentType: "application/json", body: JSON.stringify([{ id: 10, name: "Meyve", parentIds: [] }]),
    }));
}

const similarLink = (page: Page, name: string) =>
    page.locator("section").filter({ has: page.getByRole("heading", { name: "Benzer ürünler" }) }).getByRole("link", { name, exact: true });

/** "Benzer ürünler"deki ürün adı bağlantısını klavyeyle açar (SPA içi geçiş, sayfa yeniden yüklenmez). */
async function openSimilar(page: Page, name: string) {
    await similarLink(page, name).focus();
    await page.keyboard.press("Enter");
}

// ---------------------------------------------------------------------------------------------
// QA-R1: Ürün sayfasından "Benzer ürünler" ile başka ürüne geçince değerlendirme bölümü sıfırlanmıyor.
// ---------------------------------------------------------------------------------------------

test("QA-R1a: benzer ürüne geçince önceki ürünün 'Değerlendirmeniz yayımlandı.' bildirimi yeni üründe görünmez", async ({ page }) => {
    const { state, goto } = await open(page, (mock) => {
        mock.reviews.eligibility[1] = "CAN_REVIEW";
        mock.reviews.eligibility[2] = "CAN_REVIEW";
    });
    await withSimilarProducts(page, state);
    await goto();
    await form(page).getByRole("radio", { name: "5 yıldız" }).click();
    await textarea(page).fill("Elma için yazdığım yorum, çok iyi.");
    await form(page).getByRole("button", { name: "Gönder" }).click();
    await expect(section(page)).toContainText("Değerlendirmeniz yayımlandı.");

    await openSimilar(page, "Armut");
    await expect(page.getByRole("heading", { name: "Armut", level: 1 })).toBeVisible();
    await expect(form(page)).toBeVisible();
    // Armut için hiçbir şey yayımlanmadı: Elma'nın bildirimi burada görünmemeli.
    await expect(section(page)).not.toContainText("Değerlendirmeniz yayımlandı.");
});

test("QA-R1b: benzer ürüne geçince yeni ürünün durumu yüklenirken önceki ürünün kendi yorumu gösterilmez", async ({ page }) => {
    const mine = storeReview(7, { productId: 1, mine: true, text: "ELMA-YORUMU: bu yorum yalnızca Elma'ya ait." });
    const { state, goto } = await open(page, () => {}, [mine]);
    await withSimilarProducts(page, state);
    await goto();
    await expect(own(page)).toContainText("ELMA-YORUMU");

    const slowMe = gate();
    state.reviews.planned.push({ key: "GET /api/products/2/reviews/me", answer: { gate: slowMe.promise } });
    await openSimilar(page, "Armut");
    await expect(page.getByRole("heading", { name: "Armut", level: 1 })).toBeVisible();
    // Armut sayfasında Elma'nın yorumu "Sizin değerlendirmeniz" olarak (düzenle/sil düğmeleriyle) görünmemeli.
    await expect(section(page)).not.toContainText("ELMA-YORUMU", { timeout: 2000 });
    slowMe.release({ status: 200, body: { eligibility: "NOT_PURCHASED", review: null, nameOptions: state.reviews.nameOptions } });
});

test("QA-R1c: önceki üründe liste yüklenemediyse benzer ürüne geçince yeni ürünün yorumları yine de yüklenir", async ({ page }) => {
    const { state, goto } = await open(page, () => {}, [storeReview(3, { productId: 2, text: "ARMUT-YORUMU: sulu ve tatlı." })]);
    await withSimilarProducts(page, state);
    // Geliştirme modunda (StrictMode) ilk istek iki kez gider: ikisi de 500 alsın.
    for (let i = 0; i < 2; i += 1) {
        state.reviews.planned.push({ key: "GET /api/products/1/reviews", answer: { status: 500, body: { status: 500, code: "INTERNAL_ERROR", message: "x" } } });
    }
    await goto();
    await expect(section(page)).toContainText("Değerlendirmeler şu anda yüklenemedi.");

    await openSimilar(page, "Armut");
    await expect(page.getByRole("heading", { name: "Armut", level: 1 })).toBeVisible();
    await expect(section(page)).toContainText("ARMUT-YORUMU");
});

// ---------------------------------------------------------------------------------------------
// QA-R2: Oturum düşünce girişe gidiliyor ama geri dönüş adresi (next) verilmiyor (kriter 49).
// ---------------------------------------------------------------------------------------------

test("QA-R2: form açıkken oturum düşerse giriş sayfasına aynı ürüne dönüş adresiyle (next) gidilir", async ({ page }) => {
    const { state, goto } = await open(page, (mock) => { mock.reviews.eligibility[1] = "CAN_REVIEW"; });
    let expired = false;
    await page.route("**/api/auth/refresh", (route) => (expired
        ? route.fulfill({ status: 401, contentType: "application/json", body: JSON.stringify({ status: 401, message: "Unauthorized" }) })
        : route.fallback()));
    await goto();
    await form(page).getByRole("radio", { name: "4 yıldız" }).click();
    await textarea(page).fill("Oturumum düşmeden önce yazdım.");

    expired = true;
    state.reviews.planned.push({ key: "POST /api/products/1/reviews", answer: { status: 401, body: { status: 401, message: "Unauthorized" } } });
    await form(page).getByRole("button", { name: "Gönder" }).click();
    await expect(page).toHaveURL(/\/login/);
    expect(decodeURIComponent(page.url())).toContain("next=/product/1");
});

// ---------------------------------------------------------------------------------------------
// QA-R3: Siparişlerim bağlantıları (GET /api/reviews/mine) modül önbelleğinde: çıkış/giriş sonrası
// başka kullanıcıya önceki kullanıcının yorum durumu gösteriliyor.
// ---------------------------------------------------------------------------------------------

test("QA-R3: çıkış yapıp başka kullanıcıyla girince Siparişlerim'de önceki kullanıcının yorum bağlantısı görünmez", async ({ page }) => {
    const { state, goto } = await open(page, (mock) => {
        mock.orders = [order(1, { status: "DELIVERED" })];
        mock.reviews.reviews = [storeReview(5, { productId: 1, mine: true, status: "IN_REVIEW" })];
    }, undefined, "/orders");
    await goto();
    await expect(page.getByRole("link", { name: "Değerlendirmeni gör / düzenle" })).toBeVisible();

    await page.getByRole("button", { name: "Hesap menüsünü aç" }).click();
    await page.getByRole("button", { name: "Çıkış yap" }).click();
    // Misafir mağaza: çıkıştan sonra mağaza misafir olarak açılır; ikinci kullanıcı menüden giriş yapar.
    await expect(page).toHaveURL(/\/home/);
    await page.getByRole("button", { name: "Hesap menüsünü aç" }).click();
    await page.getByRole("dialog", { name: "Hesap menüsü" }).getByRole("link", { name: "Giriş yap" }).click();
    await expect(page).toHaveURL(/\/login/);

    // İkinci kullanıcı: bu ürüne hiç yorum yazmamış.
    state.username = "ikinci";
    state.reviews.reviews = [];
    await page.getByPlaceholder("Kullanıcı adınız").fill("ikinci");
    await page.getByPlaceholder("Şifreniz").fill("Sifre123!");
    await page.locator("button[type=submit]").click();
    await expect(page).toHaveURL(/\/home/);

    await page.getByRole("button", { name: "Hesap menüsünü aç" }).click();
    await page.getByRole("link", { name: "Siparişlerim" }).click();
    await expect(page).toHaveURL(/\/orders/);
    await expect(page.getByRole("article").first()).toBeVisible();
    await expect(page.locator(".order-review")).toBeVisible();
    await expect(page.getByRole("link", { name: "Değerlendirmeni gör / düzenle" })).toHaveCount(0);
    await expect(page.getByRole("link", { name: "Değerlendir", exact: true })).toBeVisible();
    await expect(page.locator(".order-review")).not.toContainText("İncelemede");
});

// ---------------------------------------------------------------------------------------------
// QA-R4: Silme sonrası durum yeniden okunurken eski kart (Sil düğmesiyle) "silindi" mesajının altında kalıyor.
// ---------------------------------------------------------------------------------------------

test("QA-R4: silme başarılı olunca, durum yeniden okunurken silinen yorum kartı ve 'Sil' düğmesi görünmez", async ({ page }) => {
    const { state, goto } = await open(page, () => {}, [storeReview(7, { mine: true, text: "Silinecek yorumum burada." })]);
    await goto();
    await expect(own(page)).toBeVisible();

    const slowMe = gate();
    state.reviews.planned.push({ key: "GET /api/products/1/reviews/me", answer: { gate: slowMe.promise } });
    await own(page).getByRole("button", { name: "Sil" }).click();
    await page.getByRole("dialog").getByRole("button", { name: "Sil" }).click();
    await expect(section(page)).toContainText("Değerlendirmeniz silindi.");
    // Sunucu silmeyi onayladı: kart hâlâ "Sil" düğmesiyle duruyorsa ikinci basış 404 alır.
    await expect(own(page)).toHaveCount(0, { timeout: 2000 });
    slowMe.release({ status: 200, body: { eligibility: "CAN_REVIEW", review: null, nameOptions: state.reviews.nameOptions } });
});

// ---------------------------------------------------------------------------------------------
// QA-R5: Yorum kaydedilince özet yeniden istenmiyor, sürmekte olan (eski) istek paylaşılıyor (kriter 34).
// ---------------------------------------------------------------------------------------------

test("QA-R5: özet isteği sürerken yorum kaydedilirse özet kayıttan sonraki sayıları gösterir", async ({ page }) => {
    const { state, goto } = await open(page, (mock) => { mock.reviews.eligibility[1] = "CAN_REVIEW"; });
    const slowSummary = gate();
    state.reviews.planned.push({ key: "GET /api/products/1/reviews/summary", answer: { gate: slowSummary.promise } });
    await goto();
    await form(page).getByRole("radio", { name: "5 yıldız" }).click();
    await textarea(page).fill("Harika bir ürün, tavsiye ederim.");
    await form(page).getByRole("button", { name: "Gönder" }).click();
    await expect(section(page)).toContainText("Değerlendirmeniz yayımlandı.");

    // Kayıttan ÖNCE başlamış istek şimdi (eski sayılarla) cevaplanıyor.
    slowSummary.release({ status: 200, body: {
        ratingCount: 0, textCount: 0, averageRating: null, distribution: { 1: 0, 2: 0, 3: 0, 4: 0, 5: 0 }, aiSummary: null,
    } });
    await expect(section(page)).toContainText("5,0 ★ · 1 Değerlendirme · 1 Yorum");
});

// ---------------------------------------------------------------------------------------------
// QA-R6: Klavye ve odak.
// ---------------------------------------------------------------------------------------------

test("QA-R6a: yıldız seçici radiogroup gibi davranır: ok tuşlarıyla puan değişir, sekme sırasında tek yıldız durur", async ({ page }) => {
    const { goto } = await open(page, (mock) => { mock.reviews.eligibility[1] = "CAN_REVIEW"; });
    await goto();
    const star = (value: number) => form(page).getByRole("radio", { name: `${value} yıldız` });
    await star(3).click();
    await expect(star(3)).toBeFocused();
    await page.keyboard.press("ArrowRight");
    await expect(star(4)).toHaveAttribute("aria-checked", "true");
    await expect(star(4)).toBeFocused();
    // Roving tabindex: seçili olmayan yıldızlar sekme sırasında olmamalı.
    await expect(star(1)).toHaveAttribute("tabindex", "-1");
});

test("QA-R6b: 'Düzenle'ye basınca odak açılan formun içine gider (kaybolmaz)", async ({ page }) => {
    const { goto } = await open(page, () => {}, [storeReview(7, { mine: true, text: "Düzenlenecek yorumum." })]);
    await goto();
    await own(page).getByRole("button", { name: "Düzenle" }).click();
    await expect(form(page)).toBeVisible();
    const focusInForm = await form(page).evaluate((element) => element.contains(document.activeElement));
    expect(focusInForm).toBe(true);
});

// ---------------------------------------------------------------------------------------------
// QA-R7: Sunucunun metin reddinde (görünmez karakterler atılınca 10'dan kısa kaldı) kullanıcı sebebi öğrenemiyor.
// ---------------------------------------------------------------------------------------------

test("QA-R7: sunucu metni uzunluk yüzünden reddederse (400 INVALID_TEXT) mesaj sebebi söyler", async ({ page }) => {
    const { state, goto } = await open(page, (mock) => { mock.reviews.eligibility[1] = "CAN_REVIEW"; });
    await goto();
    // 7 görünür harf + 3 sıfır genişlikli boşluk: istemci 10 sayar, sunucu görünmezleri atıp 7 sayar.
    const text = "Güzeldi​​​";
    state.reviews.planned.push({ key: "POST /api/products/1/reviews", answer: { status: 400, body: {
        status: 400, code: "INVALID_TEXT", message: "Değerlendirme metni 10 ile 2000 karakter arasında olmalıdır.",
    } } });
    await form(page).getByRole("radio", { name: "4 yıldız" }).click();
    await textarea(page).fill(text);
    // Direktör kararı: istemci sayacı sunucu gibi görünmezleri saymaz → 7; form istek atmadan sebebi söyler.
    await expect(form(page).getByText("7 / 2000")).toBeVisible();
    await form(page).getByRole("button", { name: "Gönder" }).click();
    await expect(form(page).getByRole("alert")).toContainText("karakter");
    await expect(textarea(page)).toHaveValue(text);

    // İstemcinin geçirdiği bir metni sunucu INVALID_TEXT ile reddederse de mesaj sebebi söyler, metin korunur.
    const valid = "Güzel bir ürün, tavsiye ederim.";
    await textarea(page).fill(valid);
    await form(page).getByRole("button", { name: "Gönder" }).click();
    await expect(form(page).getByRole("alert")).toContainText("karakter");
    await expect(textarea(page)).toHaveValue(valid);
});

// ---------------------------------------------------------------------------------------------
// Regresyon (yeşil olması beklenir): kenar durumları.
// ---------------------------------------------------------------------------------------------

test("QA-G1: emoji/birleşik karakter sayacı 2000 sınırında sunucuyla aynı sayar (kod noktası)", async ({ page }) => {
    const { state, goto } = await open(page, (mock) => { mock.reviews.eligibility[1] = "CAN_REVIEW"; });
    await goto();
    await form(page).getByRole("radio", { name: "5 yıldız" }).click();
    await textarea(page).fill("😀".repeat(2001));
    await expect(form(page).getByText("2001 / 2000")).toBeVisible();
    await form(page).getByRole("button", { name: "Gönder" }).click();
    await expect(form(page).getByRole("alert")).toHaveText("Yorum en fazla 2000 karakter olabilir.");
    expect(writes(state)).toEqual([]);

    await textarea(page).fill("😀".repeat(2000));
    await expect(form(page).getByText("2000 / 2000")).toBeVisible();
    await form(page).getByRole("button", { name: "Gönder" }).click();
    await expect(section(page)).toContainText("Değerlendirmeniz yayımlandı.");
    expect(writes(state)).toHaveLength(1);
});

test("QA-G2: tam isim null gelirse seçenek pasif, eski FULL seçimli yorum düzenlenirken sansürlüye düşer, 'null' görünmez", async ({ page }) => {
    const { state, goto } = await open(page, (mock) => {
        mock.reviews.nameOptions = { FULL: null, MASKED: "Mağaza müşterisi", INITIALS: "Mağaza müşterisi" };
    }, [storeReview(7, { mine: true, nameDisplay: "FULL", displayName: "Mağaza müşterisi", text: "Eski tam isimli yorum." })]);
    await goto();
    await own(page).getByRole("button", { name: "Düzenle" }).click();
    const full = form(page).getByRole("radio", { name: /Tam isim/ });
    await expect(full).toBeDisabled();
    await expect(full).not.toBeChecked();
    await expect(section(page)).not.toContainText("null");
    await form(page).getByRole("button", { name: "Kaydet" }).click();
    await expect(own(page)).toBeVisible();
    expect(writes(state)[0]!.body).toMatchObject({ nameDisplay: "MASKED" });
});

test("QA-G3: URL'deki geçersiz sort/star değeri varsayılana döner, isteğe sızmaz", async ({ page }) => {
    const { state, goto } = await open(page, () => {}, [storeReview(1)], "/product/1?sort=%3Cscript%3E&star=9");
    await goto();
    await expect(section(page).getByRole("combobox")).toHaveValue("newest");
    await expect(section(page).getByRole("list", { name: "Yorumlar" })).toBeVisible();
    const listQueries = state.reviews.requests.filter((request) => request.path === "/api/products/1/reviews").map((request) => request.query);
    expect(listQueries.length).toBeGreaterThan(0);
    for (const query of listQueries) {
        expect(query).toContain("sort=newest");
        expect(query).not.toContain("star=");
    }
});

test("QA-G4: sıralama hızla değiştirilince geç gelen eski cevap listeyi ezmez", async ({ page }) => {
    const reviews = [
        storeReview(1, { rating: 1, text: "DUSUK puanli yorum metni.", createdAt: "2026-11-20T09:00:00Z" }),
        storeReview(2, { rating: 5, text: "YUKSEK puanli yorum metni.", createdAt: "2026-11-10T09:00:00Z" }),
    ];
    const { state, goto } = await open(page, () => {}, reviews);
    await goto();
    await expect(reviewItems(page).first()).toContainText("DUSUK");
    const slow = gate();
    state.reviews.planned.push({ key: "GET /api/products/1/reviews", answer: { gate: slow.promise } });
    await section(page).getByRole("combobox").selectOption("lowest");
    await section(page).getByRole("combobox").selectOption("highest");
    await expect(reviewItems(page).first()).toContainText("YUKSEK");
    // "En düşük" isteğinin geç gelen cevabı (yalnızca düşük puanlı) artık uygulanmamalı.
    slow.release({ status: 200, body: { items: [{ ...reviews[0], id: 99, text: "GEC-GELEN eski cevap." }], nextCursor: null } });
    await page.waitForTimeout(300);
    await expect(section(page)).not.toContainText("GEC-GELEN");
    await expect(reviewItems(page).first()).toContainText("YUKSEK");
});

test("QA-G5: 'Daha fazla göster' hızlı çift tıklamada aynı sayfa iki kez istenmez, tekrar yok", async ({ page }) => {
    const reviews = Array.from({ length: 15 }, (_, index) => storeReview(index + 1, { createdAt: `2026-11-${String(index + 1).padStart(2, "0")}T09:00:00Z` }));
    const { state, goto } = await open(page, () => {}, reviews);
    await goto();
    await expect(reviewItems(page)).toHaveCount(10);
    await section(page).getByRole("button", { name: "Daha fazla göster" }).dblclick();
    await expect(reviewItems(page)).toHaveCount(15);
    const pages = state.reviews.requests.filter((request) => request.path === "/api/products/1/reviews" && request.query.includes("cursor="));
    expect(pages).toHaveLength(1);
});

test("QA-G6: görünen isim, metin ve ürün adındaki HTML düz metin olarak görünür", async ({ page }) => {
    const payload = "<img src=x onerror=\"window.__xss=1\"><script>window.__xss=1</script>";
    const { goto } = await open(page, (mock) => {
        mock.products = [product(1, `Elma ${payload}`, 10)];
    }, [storeReview(1, { displayName: payload, text: payload })]);
    await goto();
    await expect(reviewItems(page).first()).toContainText("<script>window.__xss=1</script>");
    await expect(section(page).locator(".review-name").first()).toHaveText(payload);
    expect(await page.evaluate(() => (window as unknown as { __xss?: number }).__xss)).toBeUndefined();
    expect(await section(page).locator("img, script").count()).toBe(0);
});

/** 375 px'te yatay taşma: taşan en geniş öğeler (hata mesajında gösterilir) ve sayfa genişliği. */
async function horizontalOverflow(page: Page) {
    const culprits = await page.evaluate(() => Array.from(document.querySelectorAll("body *"))
        .filter((element) => element.getBoundingClientRect().right > 376)
        .sort((a, b) => b.getBoundingClientRect().right - a.getBoundingClientRect().right)
        .slice(0, 4).map((element) => `${element.tagName}.${element.className} ${Math.round(element.getBoundingClientRect().right)}`));
    const width = await page.evaluate(() => document.documentElement.scrollWidth);
    return { width, culprits: culprits.join(" | ") };
}

test("QA-G7: 375 px'te form, kendi yorum kartı ve uzun bölünmez metinle yatay kaydırma yok; dokunma alanları ≥ 44 px", async ({ page }) => {
    await page.setViewportSize({ width: 375, height: 800 });
    const long = "A".repeat(300);
    const { goto } = await open(page, () => {}, [storeReview(7, { mine: true, displayName: long, text: long }), storeReview(8, { displayName: long, text: long })]);
    await goto();
    await own(page).getByRole("button", { name: "Düzenle" }).click();
    await expect(form(page)).toBeVisible();
    const { width, culprits } = await horizontalOverflow(page);
    expect(width, culprits).toBeLessThanOrEqual(375);
    const small = await section(page).evaluate((root) => Array.from(root.querySelectorAll("button, a, select, label.review-name-option"))
        .map((element) => ({ text: (element.textContent ?? "").slice(0, 30), box: element.getBoundingClientRect() }))
        .filter(({ box }) => box.width > 0 && (box.height < 44 || box.width < 44))
        .map(({ text, box }) => `${text} ${Math.round(box.width)}x${Math.round(box.height)}`));
    expect(small).toEqual([]);
});

test("QA-R8: 375 px'te 60 harflik (boşluksuz) ad formdaki 'Yorumunuzda görünecek isim' önizlemesinde sayfayı yatay taşırmaz", async ({ page }) => {
    await page.setViewportSize({ width: 375, height: 800 });
    // Profil adı 60 karaktere kadar izinli (ProfileRequest @Size(max = 60)); boşluksuz 60 harf geçerli bir girdi.
    const first = "Abdurrahmanmuhammedmustafakemalettinhayrettinsadettinnurettin".slice(0, 60);
    const { goto } = await open(page, (mock) => {
        mock.reviews.eligibility[1] = "CAN_REVIEW";
        mock.reviews.nameOptions = { FULL: `${first} Yılmaz`, MASKED: `A${"*".repeat(first.length - 1)} Y*****`, INITIALS: "A. Y." };
    });
    await goto();
    await form(page).getByRole("radio", { name: `${first} Yılmaz` }).check();
    await expect(form(page)).toContainText(`Yorumunuzda görünecek isim: ${first} Yılmaz`);
    const { width, culprits } = await horizontalOverflow(page);
    expect(width, culprits).toBeLessThanOrEqual(375);
});
