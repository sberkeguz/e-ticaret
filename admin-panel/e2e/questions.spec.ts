import { expect, test, type Page } from "@playwright/test";
import { mockBackend, newState, trackConsoleErrors } from "./mock-api";

/** Soru-cevap: misafir/üye soru sorar (cevaplanana kadar görünmez), admin cevaplar ve soru yayınlanır. */

const section = (page: Page) => page.getByRole("region", { name: /Soru & Cevap/ });

test("misafir soru sorar: soru görünmez, teşekkür mesajı çıkar; yayındaki sorular cevabıyla görünür", async ({ page }) => {
    const errors = trackConsoleErrors(page);
    const state = newState({ guest: true });
    state.questions.published = [{ id: 1, question: "Kaç gramdır?", askerName: "Misafir", askedAt: "2026-12-01T09:00:00Z",
        answer: "500 gramdır.", answeredAt: "2026-12-02T09:00:00Z" }];
    await mockBackend(page, state);

    await page.goto("/product/1");
    await expect(section(page)).toContainText("Soru & Cevap (1)");
    await expect(section(page)).toContainText("Kaç gramdır?");
    await expect(section(page)).toContainText("500 gramdır.");

    const box = section(page).getByLabel("Bu ürünle ilgili sorunuzu yazın");
    await box.fill("kısa");
    await section(page).getByRole("button", { name: "Soru sor" }).click();
    await expect(section(page)).toContainText("Soru en az 10, en çok 500 karakter olmalı.");
    expect(state.questions.asked).toEqual([]);

    await box.fill("  Kutusu kaç santimdir acaba?  ");
    await section(page).getByRole("button", { name: "Soru sor" }).click();
    await expect(section(page)).toContainText("Sorunuz alındı. Mağaza cevapladığında burada yayınlanacak.");
    expect(state.questions.asked).toEqual(["Kutusu kaç santimdir acaba?"]);
    await expect(box).toHaveValue("");
    // Misafir sorusu cevaplanmadan görünmez; misafirin "Sorularınız" listesi yok.
    await expect(section(page)).not.toContainText("Kutusu kaç santimdir");
    expect(state.guestRequestsWithToken).toEqual([]);
    expect(state.unknown).toEqual([]);
    expect(errors).toEqual([]);
});

test("cevaplanmış sorular konuya göre süzülür; konu yoksa süzgeç görünmez", async ({ page }) => {
    const errors = trackConsoleErrors(page);
    const state = newState({ guest: true });
    const q = (id: number, question: string) => ({ id, question, askerName: "Misafir", askedAt: "2026-12-01T09:00:00Z",
        answer: "Cevap " + id, answeredAt: "2026-12-02T09:00:00Z" });
    state.questions.published = [q(1, "Kargo kaç günde gelir?"), q(2, "Hangi beden olmalı?"), q(3, "Kargo ücretli mi?")];
    state.questions.topics = [{ id: 10, name: "Kargo/Teslimat", count: 2 }, { id: 20, name: "Beden/Kalıp", count: 1 }];
    state.questions.topicsOf = { 1: [10], 2: [20], 3: [10] };
    await mockBackend(page, state);

    await page.goto("/product/1");
    const chips = section(page).getByRole("list", { name: "Konuya göre süz" });
    await expect(chips.getByRole("button", { name: "Tümü" })).toHaveAttribute("aria-pressed", "true");
    await chips.getByRole("button", { name: /Beden\/Kalıp/ }).click();
    await expect(section(page)).toContainText("Hangi beden olmalı?");
    await expect(section(page)).not.toContainText("Kargo kaç günde gelir?");
    await chips.getByRole("button", { name: /Kargo\/Teslimat/ }).click();
    await expect(section(page)).toContainText("Kargo kaç günde gelir?");
    await expect(section(page)).toContainText("Kargo ücretli mi?");
    await expect(section(page)).not.toContainText("Hangi beden olmalı?");
    await chips.getByRole("button", { name: "Tümü" }).click();
    await expect(section(page)).toContainText("Hangi beden olmalı?");
    // İlk yükleme geliştirme modunda iki kez olabilir; seçimler sırayla gider, "Tümü" süzgeci kaldırır.
    expect(state.questions.topicRequests.filter((t) => t !== null)).toEqual([20, 10]);
    expect(state.questions.topicRequests.at(-1)).toBeNull();
    expect(state.unknown).toEqual([]);
    expect(errors).toEqual([]);
});

test("konusu olmayan üründe soru konu süzgeci görünmez", async ({ page }) => {
    const state = newState({ guest: true });
    await mockBackend(page, state);
    await page.goto("/product/1");
    await expect(section(page)).toContainText("henüz cevaplanmış soru yok");
    await expect(section(page).getByRole("list", { name: "Konuya göre süz" })).toHaveCount(0);
});

test("çok fazla soru: hız sınırı mesajı gösterilir", async ({ page }) => {
    const state = newState({ guest: true });
    state.questions.nextAskError = { status: 429, code: "RATE_LIMITED" };
    await mockBackend(page, state);
    await page.goto("/product/1");
    await section(page).getByLabel("Bu ürünle ilgili sorunuzu yazın").fill("Bu ürün su geçirir mi?");
    await section(page).getByRole("button", { name: "Soru sor" }).click();
    await expect(section(page)).toContainText("Çok fazla soru gönderdiniz. Lütfen bir saat sonra tekrar deneyin.");
});

test("üye kendi bekleyen sorusunu görür", async ({ page }) => {
    const state = newState();
    await mockBackend(page, state);
    await page.goto("/product/1");
    await section(page).getByLabel("Bu ürünle ilgili sorunuzu yazın").fill("Rengi fotoğraftaki gibi mi?");
    await section(page).getByRole("button", { name: "Soru sor" }).click();
    await expect(section(page)).toContainText("Sorularınız");
    await expect(section(page)).toContainText("Rengi fotoğraftaki gibi mi?");
    await expect(section(page)).toContainText("Cevap bekleniyor");
    expect(state.unknown).toEqual([]);
});

test("admin bekleyen soruyu cevaplar: soru yayına geçer, rozet düşer; başka soruyu reddeder", async ({ page }) => {
    const errors = trackConsoleErrors(page);
    const state = newState({ role: "ADMIN", username: "admin" });
    const base = { productId: 1, productName: "Elma", userId: null, askerName: "Misafir", answer: null, answeredAt: null,
        status: "PENDING" as const, askedAt: "2026-12-10T09:00:00Z", version: 0,
        filterReasons: [] as string[], offensiveScore: null, offensiveVerdict: null };
    state.questions.admin = [{ ...base, id: 5, question: "Organik mi?" }, { ...base, id: 6, question: "Spam spam spam spam" }];
    await mockBackend(page, state);

    await page.goto("/admin/questions");
    await expect(page.getByRole("heading", { level: 1, name: "Ürün soruları" })).toBeVisible();
    await expect(page.getByRole("link", { name: /Sorular/ })).toContainText("2");

    const first = page.getByRole("listitem", { name: "Soru #5" });
    await expect(first.getByRole("button", { name: "Cevapla ve yayınla" })).toBeDisabled();
    await first.getByLabel("Cevabınız").fill("Evet, organik sertifikalıdır.");
    await first.getByRole("button", { name: "Cevapla ve yayınla" }).click();
    await expect(page.getByRole("listitem", { name: "Soru #5" })).toHaveCount(0);
    expect(state.questions.published.map((q) => q.answer)).toEqual(["Evet, organik sertifikalıdır."]);
    await expect(page.getByRole("link", { name: /Sorular/ })).toContainText("1");

    page.once("dialog", (dialog) => { void dialog.accept(); });
    await page.getByRole("listitem", { name: "Soru #6" }).getByRole("button", { name: "Reddet" }).click();
    await expect(page.getByText("Bu durumda soru yok.")).toBeVisible();
    expect(state.questions.admin.find((q) => q.id === 6)?.status).toBe("REJECTED");

    await page.getByLabel("Durum").selectOption("PUBLISHED");
    await expect(page.getByRole("listitem", { name: "Soru #5" }).getByRole("button", { name: "Cevabı güncelle" })).toBeVisible();
    expect(state.unknown).toEqual([]);
    expect(errors).toEqual([]);
});

test("admin eski ekranla işlem yaparsa uyarı alır, liste yenilenir, ezme olmaz", async ({ page }) => {
    const state = newState({ role: "ADMIN", username: "admin" });
    state.questions.admin = [{ id: 5, productId: 1, productName: "Elma", userId: null, askerName: "Misafir", question: "Organik mi?",
        answer: null, answeredAt: null, status: "PENDING", askedAt: "2026-12-10T09:00:00Z", version: 0,
        filterReasons: [] as string[], offensiveScore: null, offensiveVerdict: null }];
    await mockBackend(page, state);
    await page.goto("/admin/questions");
    const item = page.getByRole("listitem", { name: "Soru #5" });
    await item.getByLabel("Cevabınız").fill("Benim cevabım.");
    // Bu arada başka bir admin cevapladı (sürüm arttı).
    Object.assign(state.questions.admin[0]!, { status: "PUBLISHED", answer: "Diğer adminin cevabı.", version: 1 });
    await item.getByRole("button", { name: "Cevapla ve yayınla" }).click();
    await expect(page.getByRole("alert")).toContainText("başka bir yönetici tarafından değiştirildi");
    await expect(page.getByText("Bu durumda soru yok.")).toBeVisible();
    expect(state.questions.admin[0]!.answer).toBe("Diğer adminin cevabı.");
    expect(state.questions.actions).toEqual([]);
    expect(state.unknown).toEqual([]);
});

test("409 sonrası diğer adminin cevabı taslağın yanında görünür, istenirse taslak bırakılır", async ({ page }) => {
    const state = newState({ role: "ADMIN", username: "admin" });
    state.questions.admin = [{ id: 6, productId: 1, productName: "Elma", userId: null, askerName: "Misafir", question: "Organik mi?",
        answer: "Evet.", answeredAt: "2026-12-10T10:00:00Z", status: "PUBLISHED", askedAt: "2026-12-10T09:00:00Z", version: 1,
        filterReasons: [] as string[], offensiveScore: null, offensiveVerdict: null }];
    await mockBackend(page, state);
    await page.goto("/admin/questions");
    await page.getByLabel("Durum").selectOption("PUBLISHED");
    const item = page.getByRole("listitem", { name: "Soru #6" });
    await item.getByLabel("Cevap (düzeltebilirsiniz)").fill("Benim düzeltmem.");
    Object.assign(state.questions.admin[0]!, { answer: "Diğer adminin düzeltmesi.", version: 2 });
    await item.getByRole("button", { name: "Cevabı güncelle" }).click();
    const note = item.getByRole("note", { name: "Başka yöneticinin değişikliği" });
    await expect(note).toContainText("Diğer adminin düzeltmesi.");
    await expect(item.getByLabel("Cevap (düzeltebilirsiniz)")).toHaveValue("Benim düzeltmem.");
    await note.getByRole("button", { name: "Taslağımı bırak, şu anki cevabı göster" }).click();
    await expect(item.getByLabel("Cevap (düzeltebilirsiniz)")).toHaveValue("Diğer adminin düzeltmesi.");
    await expect(note).toBeHidden();
    expect(state.questions.actions).toEqual([]);
    expect(state.unknown).toEqual([]);
});

test("yapay zekâ işaretli soruda küfür kararı saklanır; soru listede kalır ve cevaplanabilir", async ({ page }) => {
    const errors = trackConsoleErrors(page);
    const state = newState({ role: "ADMIN", username: "admin" });
    const base = { productId: 1, productName: "Elma", userId: null, askerName: "Misafir", answer: null, answeredAt: null,
        status: "PENDING" as const, askedAt: "2026-12-10T09:00:00Z", version: 0, offensiveVerdict: null };
    state.questions.admin = [
        { ...base, id: 9, question: "Bu kaba soru kaç gram geliyor?", filterReasons: ["AI_OFFENSIVE"], offensiveScore: 0.4 },
        { ...base, id: 10, question: "Temiz bir soru metni burada", filterReasons: [], offensiveScore: 0.01 },
        { ...base, id: 11, question: "Henüz denetlenmemiş bir soru", filterReasons: [], offensiveScore: null },
        { ...base, id: 12, status: "PUBLISHED", answer: "Evet.", question: "Cevaptan sonra denetlenen soru", filterReasons: [], offensiveScore: 0.97 }];
    await mockBackend(page, state);
    await page.goto("/admin/questions");
    const flagged = page.getByRole("listitem", { name: "Soru #9" });
    await expect(flagged.getByLabel("Soru etiketleri")).toContainText("Yapay zekâ: küfür olabilir");
    await expect(page.getByRole("listitem", { name: "Soru #10" }).getByLabel("Soru etiketleri")).toHaveCount(0);
    await expect(page.getByRole("listitem", { name: "Soru #11" }).getByRole("group", { name: "Küfür kararı" })).toHaveCount(0);

    await flagged.getByLabel("Cevabınız").fill("500 gram geliyor.");
    await flagged.getByRole("button", { name: "Küfür yok" }).click();
    await expect(flagged.getByRole("button", { name: "Küfür yok" })).toHaveAttribute("aria-pressed", "true");
    await expect(flagged).toContainText("Kaydedildi");
    await flagged.getByRole("button", { name: "Küfür var" }).click();
    await expect(flagged.getByRole("button", { name: "Küfür var" })).toHaveAttribute("aria-pressed", "true");
    expect(state.questions.verdicts).toEqual([{ id: 9, offensive: false }, { id: 9, offensive: true }]);

    // Karar taslağı silmez, soruyu kapatmaz: küfür denmiş soru da cevaplanır.
    await expect(flagged.getByLabel("Cevabınız")).toHaveValue("500 gram geliyor.");
    await flagged.getByRole("button", { name: "Cevapla ve yayınla" }).click();
    await expect(flagged).toHaveCount(0);
    expect(state.questions.actions).toEqual([{ id: 9, action: "answer", version: 0 }]);

    // Cevaptan sonra gelen puan etiketsizdir: "küfür bulmadı" denmez.
    await page.getByLabel("Durum").selectOption("PUBLISHED");
    const late = page.getByRole("listitem", { name: "Soru #12" });
    await expect(late).toContainText("Sizce bu soruda küfür var mı?");
    await expect(late).not.toContainText("küfür bulmadı");
    expect(errors).toEqual([]);
});
