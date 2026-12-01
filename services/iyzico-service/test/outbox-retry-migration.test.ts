import { randomUUID } from "node:crypto";
import { readdirSync, readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";
import pg from "pg";
import { afterAll, beforeAll, describe, expect, inject, it } from "vitest";

const MIGRATION = "20261130000000_outbox_retry";
const migrationsDir = fileURLToPath(new URL("../prisma/migrations/", import.meta.url));

/**
 * Canlı veritabanında migration: önceki sürümün şemasına, gönderilmemiş ve gönderilmiş satırlar varken
 * uygulanır. Hiçbir satır silinmez, yükü değişmez; yalnız gönderilmemiş satırların attempt_id'si,
 * yükteki geçerli bir UUID'den doldurulur. Bozuk/eksik değer migration'ı düşürmez, NULL kalır.
 * Ayrı, geçici bir veritabanında çalışır (testlerin ortak veritabanına dokunmaz).
 */
describe(`migration ${MIGRATION}`, () => {
  const database = `mig_${randomUUID().replaceAll("-", "")}`;
  let root: pg.Client;
  let client: pg.Client;

  beforeAll(async () => {
    const url = new URL(inject("databaseUrl"));
    url.search = "";
    root = new pg.Client({ connectionString: url.toString() });
    await root.connect();
    await root.query(`CREATE DATABASE "${database}"`);
    url.pathname = `/${database}`;
    // Prisma, adresteki ?schema=iyzico ile aynı arama yolunu kullanır.
    client = new pg.Client({ connectionString: url.toString(), options: "-c search_path=iyzico" });
    await client.connect();
    for (const name of readdirSync(migrationsDir).filter((entry) => /^\d{14}_/.test(entry)).sort()) {
      if (name >= MIGRATION) {
        break;
      }
      await client.query(readFileSync(`${migrationsDir}${name}/migration.sql`, "utf8"));
    }
  });
  afterAll(async () => {
    await client?.end();
    await root?.query(`DROP DATABASE IF EXISTS "${database}"`);
    await root?.end();
  });

  it("gönderilmemiş satırların attempt_id'sini yükten doldurur; geçersiz değer NULL kalır; satır kaybolmaz", async () => {
    const attempt = randomUUID();
    const rows: [string, unknown, boolean][] = [
      ["valid", { data: { attemptId: attempt } }, false],
      ["upper", { data: { attemptId: attempt.toUpperCase() } }, false],
      ["published", { data: { attemptId: randomUUID() } }, true],
      ["notUuid", { data: { attemptId: "deneme-1" } }, false],
      ["number", { data: { attemptId: 42 } }, false],
      ["noData", { traceId: "x" }, false],
      ["dataString", { data: "metin" }, false],
      ["array", [1, 2], false],
    ];
    const ids = Object.fromEntries(rows.map(([name]) => [name, randomUUID()]));
    for (const [name, payload, published] of rows) {
      await client.query(
        `INSERT INTO outbox_messages (id, exchange, routing_key, type, payload, created_at, published_at)
         VALUES ($1, 'payments', 'payment.succeeded', 'PaymentSucceeded', $2, now(), $3)`,
        [ids[name], JSON.stringify(payload), published ? new Date() : null],
      );
    }
    const before = (await client.query(`SELECT id, payload FROM outbox_messages ORDER BY id`)).rows;

    await client.query(readFileSync(`${migrationsDir}${MIGRATION}/migration.sql`, "utf8"));

    const after = await client.query<{ id: string; payload: unknown; attempt_id: string | null; next_attempt_at: Date | null }>(
      `SELECT id, payload, attempt_id, next_attempt_at FROM outbox_messages ORDER BY id`,
    );
    expect(after.rows.map(({ id, payload }) => ({ id, payload }))).toEqual(before);
    const attemptOf = (name: string) => after.rows.find((row) => row.id === ids[name])!.attempt_id;
    expect(attemptOf("valid")).toBe(attempt);
    expect(attemptOf("upper")).toBe(attempt);
    expect(attemptOf("published")).toBeNull(); // gönderilmiş satır sıralamaya katılmaz, dokunulmaz
    for (const name of ["notUuid", "number", "noData", "dataString", "array"]) {
      expect(attemptOf(name), name).toBeNull();
    }
    expect(after.rows.every((row) => row.next_attempt_at === null)).toBe(true);

    const index = await client.query(
      `SELECT indexdef FROM pg_indexes WHERE schemaname = 'iyzico' AND indexname = 'ix_outbox_attempt_unpublished'`,
    );
    expect(index.rows[0]?.indexdef).toMatch(/\(attempt_id, created_at\) WHERE \(published_at IS NULL\)/);
  });
});
