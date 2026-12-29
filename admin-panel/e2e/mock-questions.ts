import type { Route } from "@playwright/test";
import type { AdminQuestion, OwnQuestion, PublicQuestion } from "../src/questions";

/** Soru-cevap için sahte backend durumu. Yeni soru PENDING olarak admin listesine ve (üyeyse) mine'a düşer. */
export interface QuestionsMock {
    published: PublicQuestion[];
    mine: OwnQuestion[];
    admin: AdminQuestion[];
    /** POST ile gelen soru metinleri. */
    asked: string[];
    /** Sıradaki soru isteğine verilecek hata (ör. 429); bir kez kullanılır. */
    nextAskError: { status: number; code: string } | null;
    nextId: number;
    /** Gelen admin işlemleri (gönderilen sürümle). */
    actions: { id: number; action: string; version: number }[];
    /** Gelen "küfür var / yok" kararları. */
    verdicts: { id: number; offensive: boolean }[];
    /** Konu süzgeci: konu sayıları ve hangi sorunun hangi konularda olduğu (soru id → konu id'leri). */
    topics: { id: number; name: string; count: number }[];
    topicsOf: Record<number, number[]>;
    /** Gelen liste isteklerindeki konu parametresi (yoksa null). */
    topicRequests: (number | null)[];
}

export const newQuestionsMock = (overrides: Partial<QuestionsMock> = {}): QuestionsMock => ({
    published: [], mine: [], admin: [], asked: [], nextAskError: null, nextId: 100, actions: [], verdicts: [],
    topics: [], topicsOf: {}, topicRequests: [], ...overrides,
});

const json = (route: Route, body: unknown, status = 200) =>
    route.fulfill({ status, contentType: "application/json", body: JSON.stringify(body) });

interface QuestionRequest { method: string; path: string; body: Record<string, unknown>; guest: boolean }

export async function handleQuestionRoute(route: Route, mock: QuestionsMock, { method, path, body, guest }: QuestionRequest): Promise<boolean> {
    let match: RegExpMatchArray | null;
    if (/^\/api\/products\/\d+\/questions\/topics$/.test(path) && method === "GET") {
        await json(route, mock.topics);
        return true;
    }
    if ((match = path.match(/^\/api\/products\/(\d+)\/questions$/))) {
        const productId = Number(match[1]);
        if (method === "GET") {
            const raw = new URL(route.request().url()).searchParams.get("topic");
            const topic = raw === null ? null : Number(raw);
            mock.topicRequests.push(topic);
            const items = topic === null ? mock.published : mock.published.filter((q) => (mock.topicsOf[q.id] ?? []).includes(topic));
            await json(route, { items, total: items.length, page: 0, size: 10, mine: guest ? [] : mock.mine });
            return true;
        }
        if (method === "POST") {
            if (mock.nextAskError) {
                const error = mock.nextAskError;
                mock.nextAskError = null;
                await json(route, { status: error.status, code: error.code, message: "x" }, error.status);
                return true;
            }
            const question = String(body.question ?? "");
            mock.asked.push(question);
            const id = mock.nextId++;
            const now = new Date().toISOString();
            if (!guest) mock.mine.unshift({ id, question, askedAt: now, status: "PENDING" });
            mock.admin.push({ id, productId, productName: `Ürün ${productId}`, userId: guest ? null : 7, askerName: guest ? "Misafir" : "A*** Y****",
                question, answer: null, status: "PENDING", askedAt: now, answeredAt: null, version: 0,
                filterReasons: [], offensiveScore: null, offensiveVerdict: null });
            await json(route, { id, status: "PENDING" }, 201);
            return true;
        }
    }
    if (path === "/api/admin/questions/pending-count") {
        await json(route, { count: mock.admin.filter((q) => q.status === "PENDING").length });
        return true;
    }
    if (path === "/api/admin/questions" && method === "GET") {
        const status = new URL(route.request().url()).searchParams.get("status") ?? "PENDING";
        const items = mock.admin.filter((q) => q.status === status);
        await json(route, { items, total: items.length, page: 0, size: 20 });
        return true;
    }
    if ((match = path.match(/^\/api\/admin\/questions\/(\d+)\/(answer|reject)$/)) && method === "PUT") {
        const found = mock.admin.find((q) => q.id === Number(match![1]));
        if (!found) {
            await json(route, { status: 404, code: "RESOURCE_NOT_FOUND", message: "Soru bulunamadı." }, 404);
            return true;
        }
        if (body.version !== found.version) {
            await json(route, { status: 409, code: "QUESTION_CHANGED", message: "x" }, 409);
            return true;
        }
        mock.actions.push({ id: found.id, action: match[2] ?? "", version: Number(body.version) });
        found.version += 1;
        if (match[2] === "answer") {
            found.answer = String(body.answer ?? "");
            found.status = "PUBLISHED";
            found.answeredAt = new Date().toISOString();
            mock.published = mock.published.filter((q) => q.id !== found.id);
            mock.published.unshift({ id: found.id, question: found.question, askerName: found.askerName, askedAt: found.askedAt,
                answer: found.answer, answeredAt: found.answeredAt });
        } else {
            found.status = "REJECTED";
            mock.published = mock.published.filter((q) => q.id !== found.id);
        }
        mock.mine = mock.mine.filter((q) => q.id !== found.id);
        await json(route, found);
        return true;
    }
    if ((match = path.match(/^\/api\/admin\/questions\/(\d+)\/offensive-verdict$/)) && method === "PUT") {
        const found = mock.admin.find((q) => q.id === Number(match![1]));
        if (!found) {
            await json(route, { status: 404, code: "RESOURCE_NOT_FOUND", message: "Soru bulunamadı." }, 404);
            return true;
        }
        found.offensiveVerdict = body.offensive === true;
        mock.verdicts.push({ id: found.id, offensive: found.offensiveVerdict });
        await json(route, found);
        return true;
    }
    return false;
}
