import { expect, test, type Page } from "@playwright/test";
import { mockBackend, newState, trackConsoleErrors } from "./mock-api";

/** Yönetici: yorum yapay zekâsı şeridi. Sahip 2026-12-16: yapay zekâ hep açık, düğme yalnız özet yazarı. */
async function openWithPower(page: Page, path: string, initial: { state: string; summaryOn: boolean }) {
    await mockBackend(page, newState({ role: "ADMIN", username: "yonetici" }));
    const power = { ...initial, pendingReviews: 12 };
    const posts: unknown[] = [];
    await page.route("**/api/admin/review-ai/power", async (route) => {
        if (route.request().method() === "POST") {
            const body = route.request().postDataJSON() as { on: boolean };
            posts.push(body);
            power.summaryOn = body.on;
            await route.fulfill({ json: power });
            return;
        }
        await route.fulfill({ json: power });
    });
    await page.goto(path);
    return { power, posts, bar: page.getByRole("region", { name: "Yorum yapay zekâsı" }) };
}

test("yapay zekâ açılırken bekler, açılınca Açık olur; düğme yalnız özet yazarını açıp kapatır", async ({ page }) => {
    const errors = trackConsoleErrors(page);
    const { bar, posts, power } = await openWithPower(page, "/admin/reviews", { state: "STARTING", summaryOn: false });
    await expect(bar.getByRole("status")).toHaveText("Yorum yapay zekâsı: Açılıyor…");
    await expect(bar).toContainText("Sırada bekleyen yorum: 12");
    power.state = "ON"; // servis açıldı; şerit açılırken 2 sn'de bir sorar
    power.pendingReviews = 0;
    await expect(bar.getByRole("status")).toHaveText("Yorum yapay zekâsı: Açık");
    await expect(bar).toContainText("Sırada bekleyen yorum: 0");
    await expect(bar).toContainText("Özet yazarı: Kapalı");
    expect(posts).toEqual([]);

    await bar.getByRole("button", { name: "Özeti aç" }).click();
    await expect(bar).toContainText("Özet yazarı: Açık");
    await expect(bar.getByRole("status")).toHaveText("Yorum yapay zekâsı: Açık");
    await bar.getByRole("button", { name: "Özeti kapat" }).click();
    await expect(bar).toContainText("Özet yazarı: Kapalı");
    await expect(bar.getByRole("status")).toHaveText("Yorum yapay zekâsı: Açık");
    expect(posts).toEqual([{ on: true }, { on: false }]);
    expect(errors).toEqual([]);
});

test("şerit diğer sayfalarda yalnız servis çalışmıyorken görünür; özet kapalı olması şerit açmaz", async ({ page }) => {
    const { bar, power } = await openWithPower(page, "/admin/brand", { state: "NO_RESPONSE", summaryOn: false });
    await expect(bar).toContainText("Servis yanıt vermiyor");
    power.state = "ON";
    await page.reload();
    await expect(page.getByRole("heading", { level: 1 })).toBeVisible();
    await expect(bar).toHaveCount(0);
});

test("servis yanıt vermiyorsa ve hata varsa açıklama yazar; düğme kurulu değilse şerit yoktur", async ({ page }) => {
    const { bar, power } = await openWithPower(page, "/admin/reviews", { state: "NO_RESPONSE", summaryOn: true });
    await expect(bar).toContainText("Servis yanıt vermiyor");
    power.state = "ERROR";
    await page.reload();
    await expect(bar).toContainText("kendiliğinden yeniden denenir");
    power.state = "DISABLED";
    await page.reload();
    await expect(page.getByRole("heading", { level: 1 })).toBeVisible();
    await expect(bar).toHaveCount(0);
});
