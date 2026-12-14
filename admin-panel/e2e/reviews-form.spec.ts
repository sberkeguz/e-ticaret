import { expect, test, type Page } from "@playwright/test";
import { mockBackend, newState, trackConsoleErrors, type MockAnswer, type MockState } from "./mock-api";
import { storeReview, type MockReview } from "./mock-reviews";

/** Ürün sayfasında yorum yazma (P16): hak durumları, form, gönderim, düzenleme, silme. */

const section = (page: Page) => page.getByRole("region", { name: "Değerlendirmeler" });
const form = (page: Page) => section(page).getByRole("form", { name: "Değerlendirme formu" });
const own = (page: Page) => section(page).getByRole("region", { name: "Sizin değerlendirmeniz" });
const writes = (state: MockState) => state.reviews.requests.filter((request) => request.method !== "GET");

async function openProduct(page: Page, setup: (state: MockState) => void = () => {}, reviews: MockReview[] = []) {
    const errors = trackConsoleErrors(page);
    const state = newState();
    state.reviews.reviews = reviews;
    setup(state);
    await mockBackend(page, state);
    await page.goto("/product/1");
    await expect(page.getByRole("heading", { name: "Elma" })).toBeVisible();
    return { state, errors };
}

const canReview = (state: MockState) => { state.reviews.eligibility[1] = "CAN_REVIEW"; };

test("satın almamış kullanıcı formu görmez, sebebi yazar", async ({ page }) => {
    await openProduct(page);
    await expect(section(page)).toContainText("Yalnızca bu ürünü satın alıp teslim alan müşteriler değerlendirme yapabilir.");
    await expect(form(page)).toHaveCount(0);
});

test("siparişi teslim edilmemiş kullanıcı formu görmez, teslimden sonra yazabileceğini görür", async ({ page }) => {
    await openProduct(page, (state) => { state.reviews.eligibility[1] = "NOT_DELIVERED"; });
    await expect(section(page)).toContainText("Ürün teslim edildikten sonra değerlendirme yapabilirsiniz.");
    await expect(form(page)).toHaveCount(0);
});

test("yöneticiye form ve hak mesajı gösterilmez, /me istenmez", async ({ page }) => {
    const { state } = await openProduct(page, (mock) => { mock.role = "ADMIN"; mock.username = "yonetici"; });
    await expect(section(page)).toContainText("Değerlendirmeler");
    await expect(section(page).getByText("Henüz değerlendirme yok")).toBeVisible();
    await expect(form(page)).toHaveCount(0);
    await expect(section(page)).not.toContainText("satın alıp");
    expect(state.reviews.requests.filter((request) => request.path.endsWith("/reviews/me"))).toEqual([]);
});

test("form: puan zorunlu, metin 10 karakterden kısa olamaz, sayaç görünür; hatalı formda istek atılmaz", async ({ page }) => {
    const { state } = await openProduct(page, canReview);
    await expect(form(page).getByText("0 / 2000")).toBeVisible();
    await form(page).getByRole("button", { name: "Gönder" }).click();
    await expect(form(page)).toContainText("Lütfen 1 ile 5 arasında puan verin.");

    await form(page).getByRole("radio", { name: "4 yıldız" }).click();
    await expect(form(page).getByRole("radio", { name: "4 yıldız" })).toHaveAttribute("aria-checked", "true");
    await form(page).getByLabel("Yorumunuz (isteğe bağlı)").fill("Kısa 👍");
    await expect(form(page).getByText("6 / 2000")).toBeVisible();
    await form(page).getByRole("button", { name: "Gönder" }).click();
    await expect(form(page)).toContainText("Yorum en az 10 karakter olmalı.");
    expect(writes(state)).toEqual([]);
});

test("görünen isim: üç seçenek ve canlı önizleme, varsayılan sansürlü; tam isim yoksa pasif ve 'null' yazmaz", async ({ page }) => {
    await openProduct(page, canReview);
    await expect(form(page).getByRole("radio", { name: "A*** Y*****" })).toBeChecked();
    await expect(form(page)).toContainText("Yorumunuzda görünecek isim: A*** Y*****");
    await form(page).getByRole("radio", { name: "A. Y." }).check();
    await expect(form(page)).toContainText("Yorumunuzda görünecek isim: A. Y.");
    await form(page).getByRole("radio", { name: "Ayşe Yılmaz" }).check();
    await expect(form(page)).toContainText("Yorumunuzda görünecek isim: Ayşe Yılmaz");
});

test("ad ya da soyad eksikse 'tam isim' seçeneği pasif", async ({ page }) => {
    await openProduct(page, (state) => {
        canReview(state);
        state.reviews.nameOptions = { FULL: null, MASKED: "Mağaza müşterisi", INITIALS: "Mağaza müşterisi" };
    });
    const full = form(page).getByRole("radio", { name: /Tam isim/ });
    await expect(full).toBeDisabled();
    await expect(form(page)).toContainText("Yorumunuzda görünecek isim: Mağaza müşterisi");
    await expect(page.getByText("null")).toHaveCount(0);
});

test("gönderim: düğme pasif ve 'Gönderiliyor…', çift tıklama tek istek; yayımlanınca mesaj ve kart, sayılar yenilenir", async ({ page }) => {
    let release: (answer: MockAnswer) => void = () => {};
    const { state, errors } = await openProduct(page, canReview, [storeReview(1, { rating: 2 })]);
    await expect(section(page)).toContainText("2,0 ★ · 1 Değerlendirme · 1 Yorum");

    await form(page).getByRole("radio", { name: "4 yıldız" }).click();
    await form(page).getByLabel("Yorumunuz (isteğe bağlı)").fill("  Gayet güzel, tavsiye ederim.  ");
    await form(page).getByRole("radio", { name: "A. Y." }).check();
    state.reviews.planned.push({ key: "POST /api/products/1/reviews", answer: { gate: new Promise<MockAnswer>((resolve) => { release = resolve; }) } });

    const submit = form(page).getByRole("button", { name: "Gönder" });
    await submit.dblclick();
    const sending = form(page).getByRole("button", { name: "Gönderiliyor…" });
    await expect(sending).toBeDisabled();
    expect(writes(state)).toHaveLength(1);
    expect(writes(state)[0]!.body).toEqual({ rating: 4, text: "Gayet güzel, tavsiye ederim.", nameDisplay: "INITIALS" });

    // Sunucu kaydı oluşturur (planlanan cevap yerine gerçek mock davranışı).
    const created = storeReview(900, { rating: 4, text: "Gayet güzel, tavsiye ederim.", displayName: "A. Y.", mine: true, nameDisplay: "INITIALS" });
    state.reviews.reviews.push(created);
    release({ status: 201, body: { ...created, productId: undefined, user: undefined } });

    await expect(section(page).getByRole("status").filter({ hasText: "Değerlendirmeniz yayımlandı." })).toBeVisible();
    await expect(own(page)).toContainText("Yayında");
    await expect(own(page)).toContainText("Gayet güzel, tavsiye ederim.");
    // SINIRSIZ YORUM (2026-12-11): form boş olarak açık kalır.
    await expect(form(page).getByLabel("Yorumunuz (isteğe bağlı)")).toHaveValue("");
    await expect(section(page)).toContainText("3,0 ★ · 2 Değerlendirme · 2 Yorum");
    expect(writes(state)).toHaveLength(1);
    expect(errors).toEqual([]);
});

test("yalnızca yıldız: metin boşsa (ya da yalnızca boşluksa) text null gider", async ({ page }) => {
    const { state } = await openProduct(page, canReview);
    await form(page).getByRole("radio", { name: "5 yıldız" }).click();
    await form(page).getByLabel("Yorumunuz (isteğe bağlı)").fill("     ");
    await form(page).getByRole("button", { name: "Gönder" }).click();
    await expect(own(page)).toBeVisible();
    expect(writes(state)[0]!.body).toEqual({ rating: 5, text: null, nameDisplay: "MASKED" });
});

test("filtreye takılan yorum 'İncelemede' ve açıklamasıyla görünür", async ({ page }) => {
    await openProduct(page, (state) => { canReview(state); state.reviews.nextStatus = "IN_REVIEW"; });
    await form(page).getByRole("radio", { name: "3 yıldız" }).click();
    await form(page).getByLabel("Yorumunuz (isteğe bağlı)").fill("bana 0532 123 45 67 numarasından ulaşın");
    await form(page).getByRole("button", { name: "Gönder" }).click();
    await expect(own(page)).toContainText("İncelemede");
    await expect(own(page)).toContainText("Değerlendirmeniz inceleniyor; uygun bulunursa yayımlanacaktır.");
    await expect(section(page).getByText("Değerlendirmeniz yayımlandı.")).toHaveCount(0);
});

for (const [name, answer, message] of [
    ["409 ikinci yorum", { status: 409, body: { status: 409, code: "REVIEW_ALREADY_EXISTS", message: "duplicate" } },
        "Bu ürünü zaten değerlendirdiniz. Mevcut değerlendirmenizi düzenleyebilirsiniz."],
    ["429 hız sınırı", { status: 429, body: { status: 429, code: "RATE_LIMITED", message: "Too Many Requests" } },
        "Çok fazla işlem yaptınız, lütfen biraz bekleyin."],
    ["400 geçersiz", { status: 400, body: { status: 400, code: "VALIDATION_ERROR", message: "rating: must not be null" } },
        "Gönderilen bilgiler geçersiz. Lütfen kontrol edip tekrar deneyin."],
    ["403 hak yok", { status: 403, body: { status: 403, code: "REVIEW_NOT_DELIVERED", message: "x" } },
        "Ürün teslim edildikten sonra değerlendirme yapabilirsiniz."],
] as const) {
    test(`gönderim hatası (${name}): Türkçe mesaj, metin korunur, oturum kapanmaz`, async ({ page }) => {
        const { state } = await openProduct(page, canReview);
        state.reviews.planned.push({ key: "POST /api/products/1/reviews", answer: answer as MockAnswer });
        await form(page).getByRole("radio", { name: "5 yıldız" }).click();
        await form(page).getByLabel("Yorumunuz (isteğe bağlı)").fill("Bu metin kaybolmamalı.");
        await form(page).getByRole("button", { name: "Gönder" }).click();
        await expect(form(page).getByRole("alert")).toHaveText(message);
        await expect(form(page).getByLabel("Yorumunuz (isteğe bağlı)")).toHaveValue("Bu metin kaybolmamalı.");
        await expect(form(page).getByRole("button", { name: "Gönder" })).toBeEnabled();
        await expect(page).toHaveURL(/\/product\/1/);
        await expect(page.getByText(/must not|Too Many|duplicate/)).toHaveCount(0);
    });
}

test("ağ hatasında mesaj çıkar ve yazılan metin kaybolmaz", async ({ page }) => {
    const { state } = await openProduct(page, canReview);
    state.reviews.planned.push({ key: "POST /api/products/1/reviews", answer: "abort" });
    await form(page).getByRole("radio", { name: "5 yıldız" }).click();
    await form(page).getByLabel("Yorumunuz (isteğe bağlı)").fill("Bağlantı koptu ama metin duruyor.");
    await form(page).getByRole("button", { name: "Gönder" }).click();
    await expect(form(page).getByRole("alert")).toHaveText("Bağlantı kurulamadı. Lütfen tekrar deneyin.");
    await expect(form(page).getByLabel("Yorumunuz (isteğe bağlı)")).toHaveValue("Bağlantı koptu ama metin duruyor.");
});

test("düzenleme: form dolu açılır, kaydedince 'Düzenlendi' görünür", async ({ page }) => {
    const mine = storeReview(7, { mine: true, rating: 5, text: "İlk halim, gayet iyi.", nameDisplay: "INITIALS", displayName: "A. Y." });
    const { state } = await openProduct(page, () => {}, [mine]);
    await own(page).getByRole("button", { name: "Düzenle" }).click();
    await expect(form(page).getByRole("radio", { name: "5 yıldız" })).toHaveAttribute("aria-checked", "true");
    await expect(form(page).getByLabel("Yorumunuz (isteğe bağlı)")).toHaveValue("İlk halim, gayet iyi.");
    await expect(form(page).getByRole("radio", { name: "A. Y." })).toBeChecked();

    await form(page).getByRole("radio", { name: "3 yıldız" }).click();
    await form(page).getByLabel("Yorumunuz (isteğe bağlı)").fill("Fikrim değişti, orta karar.");
    await form(page).getByRole("button", { name: "Kaydet" }).click();
    await expect(own(page)).toContainText("Düzenlendi");
    await expect(own(page)).toContainText("Fikrim değişti, orta karar.");
    expect(writes(state).map((request) => `${request.method} ${request.path}`)).toEqual(["PUT /api/reviews/7"]);
    expect(writes(state)[0]!.body).toEqual({ rating: 3, text: "Fikrim değişti, orta karar.", nameDisplay: "INITIALS" });
});

test("birden çok yorum: her biri ayrı düzenlenir ve silinir; üçten fazlası düğmeyle açılır", async ({ page }) => {
    const mine = [11, 12, 13, 14].map((id) => storeReview(id, { mine: true, text: `Benim ${id}. yorumum.`, status: id === 13 ? "REJECTED" : "PUBLISHED" }));
    const { state } = await openProduct(page, () => {}, mine);
    await expect(own(page)).toHaveCount(3);
    await expect(own(page).first()).toContainText("Benim 14. yorumum.");
    await expect(form(page)).toHaveCount(1); // yeni yorum da yazılabilir
    await page.getByRole("button", { name: "Diğer 1 değerlendirmenizi göster" }).click();
    await expect(own(page)).toHaveCount(4);

    const rejected = own(page).filter({ hasText: "Benim 13. yorumum." });
    await rejected.getByRole("button", { name: "Düzenle" }).click();
    await expect(form(page)).toHaveCount(1);
    await expect(form(page).getByLabel("Yorumunuz (isteğe bağlı)")).toHaveValue("Benim 13. yorumum.");
    await form(page).getByLabel("Yorumunuz (isteğe bağlı)").fill("Düzeltilmiş yorum.");
    await form(page).getByRole("button", { name: "Kaydet" }).click();
    await expect(own(page).filter({ hasText: "Düzeltilmiş yorum." })).toHaveCount(1);

    await own(page).filter({ hasText: "Benim 11. yorumum." }).getByRole("button", { name: "Sil" }).click();
    await page.getByRole("dialog").getByRole("button", { name: "Sil" }).click();
    await expect(own(page)).toHaveCount(3);
    await expect(section(page)).not.toContainText("Benim 11. yorumum.");
    expect(writes(state).map((request) => `${request.method} ${request.path}`)).toEqual(["PUT /api/reviews/13", "DELETE /api/reviews/11"]);
});

test("reddedilen yorum: durum ve kısa sebep görünür, yakalanan kelime görünmez; düzenlenebilir", async ({ page }) => {
    await openProduct(page, () => {}, [storeReview(7, { mine: true, status: "REJECTED", statusReason: "LINK" })]);
    await expect(own(page)).toContainText("Reddedildi");
    await expect(own(page)).toContainText("bağlantı içeriyor");
    await expect(own(page).getByRole("button", { name: "Düzenle" })).toBeVisible();
});

test("yöneticinin gizlediği yorum düzenlenemez, mesajı görünür; silinebilir", async ({ page }) => {
    await openProduct(page, () => {}, [storeReview(7, { mine: true, status: "HIDDEN" })]);
    await expect(own(page)).toContainText("Admin gizledi");
    await expect(own(page)).toContainText("Bu değerlendirme yönetici tarafından yayından kaldırıldı.");
    await expect(own(page).getByRole("button", { name: "Düzenle" })).toHaveCount(0);
    await expect(own(page).getByRole("button", { name: "Sil" })).toBeVisible();
});

test("silme: onay sorulur, vazgeçilebilir; onaylanınca silinir, form yeniden açılır, sayılar güncellenir", async ({ page }) => {
    const { state } = await openProduct(page, canReview, [storeReview(7, { mine: true, rating: 1 }), storeReview(8, { rating: 5 })]);
    await expect(section(page)).toContainText("3,0 ★ · 2 Değerlendirme · 2 Yorum");

    await own(page).getByRole("button", { name: "Sil" }).click();
    const dialog = page.getByRole("dialog");
    await expect(dialog).toContainText("Değerlendirmeniz silinecek. Emin misiniz?");
    await dialog.getByRole("button", { name: "Vazgeç" }).click();
    await expect(dialog).toHaveCount(0);
    expect(writes(state)).toEqual([]);

    await own(page).getByRole("button", { name: "Sil" }).click();
    await page.getByRole("dialog").getByRole("button", { name: "Sil" }).click();
    await expect(section(page).getByText("Değerlendirmeniz silindi.")).toBeVisible();
    await expect(own(page)).toHaveCount(0);
    await expect(form(page)).toBeVisible();
    await expect(section(page)).toContainText("5,0 ★ · 1 Değerlendirme · 1 Yorum");
    expect(writes(state).map((request) => `${request.method} ${request.path}`)).toEqual(["DELETE /api/reviews/7"]);
});

test("düzenlerken yönetici gizlemişse (409) mesaj çıkar", async ({ page }) => {
    const { state } = await openProduct(page, () => {}, [storeReview(7, { mine: true })]);
    await own(page).getByRole("button", { name: "Düzenle" }).click();
    state.reviews.reviews[0]!.status = "HIDDEN";
    await form(page).getByRole("button", { name: "Kaydet" }).click();
    await expect(form(page).getByRole("alert")).toHaveText("Bu değerlendirme yönetici tarafından yayından kaldırıldı.");
});
