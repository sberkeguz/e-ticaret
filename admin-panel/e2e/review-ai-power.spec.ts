import { expect, test, type Page } from "@playwright/test";
import { mockBackend, newState, trackConsoleErrors } from "./mock-api";

/** Yönetici: yorum yapay zekâsını açma/kapatma şeridi. Sahte servis, istenen duruma ikinci sorguda ulaşır. */
async function openWithPower(page: Page, path: string, initial: { state: string; wanted: boolean }) {
    await mockBackend(page, newState({ role: "ADMIN", username: "yonetici" }));
    const power = { ...initial, pendingReviews: 12 };
    const posts: unknown[] = [];
    await page.route("**/api/admin/review-ai/power", async (route) => {
        if (route.request().method() === "POST") {
            const body = route.request().postDataJSON() as { on: boolean };
            posts.push(body);
            power.wanted = body.on;
            power.state = body.on ? "STARTING" : "STOPPING";
            await route.fulfill({ json: power });
            return;
        }
        await route.fulfill({ json: power });
        if (power.state === "STARTING") { power.state = "ON"; power.pendingReviews = 0; }
        if (power.state === "STOPPING") power.state = "OFF";
    });
    await page.goto(path);
    return { power, posts, bar: page.getByRole("region", { name: "Yorum yapay zekâsı" }) };
}

test("kapalıyken her yönetici sayfasında kırmızı şerit; açınca Açılıyor, sonra Açık olur", async ({ page }) => {
    const errors = trackConsoleErrors(page);
    const { bar, posts } = await openWithPower(page, "/admin/reviews", { state: "OFF", wanted: false });
    await expect(bar.getByRole("status")).toHaveText("Yorum yapay zekâsı: Kapalı");
    await expect(bar).toContainText("Sırada bekleyen yorum: 12");
    await bar.getByRole("button", { name: "Aç", exact: true }).click();
    await expect(bar.getByRole("status")).toHaveText("Yorum yapay zekâsı: Açılıyor…");
    await expect(bar.getByRole("status")).toHaveText("Yorum yapay zekâsı: Açık");
    await expect(bar).toContainText("Sırada bekleyen yorum: 0");
    expect(posts).toEqual([{ on: true }]);

    await bar.getByRole("button", { name: "Kapat" }).click();
    await expect(bar.getByRole("status")).toHaveText("Yorum yapay zekâsı: Kapanıyor…");
    await expect(bar.getByRole("status")).toHaveText("Yorum yapay zekâsı: Kapalı");
    expect(posts).toEqual([{ on: true }, { on: false }]);
    expect(errors).toEqual([]);
});

test("şerit diğer sayfalarda yalnız kapalıyken görünür", async ({ page }) => {
    const { bar, power } = await openWithPower(page, "/admin/brand", { state: "OFF", wanted: false });
    await expect(bar).toContainText("Kapalı");
    power.state = "ON";
    power.wanted = true;
    await page.reload();
    await expect(page.getByRole("heading", { level: 1 })).toBeVisible();
    await expect(bar).toHaveCount(0);
});

test("servis yanıt vermiyorsa ve hata varsa açıklama yazar; düğme kurulu değilse şerit yoktur", async ({ page }) => {
    const { bar, power } = await openWithPower(page, "/admin/reviews", { state: "NO_RESPONSE", wanted: true });
    await expect(bar).toContainText("Servis yanıt vermiyor");
    power.state = "ERROR";
    await page.reload();
    await expect(bar).toContainText("kendiliğinden yeniden denenir");
    power.state = "DISABLED";
    await page.reload();
    await expect(page.getByRole("heading", { level: 1 })).toBeVisible();
    await expect(bar).toHaveCount(0);
});
