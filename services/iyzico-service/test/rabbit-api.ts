import { inject } from "vitest";
import { RABBIT_ADMIN, RABBIT_IYZICO } from "./rabbit-users.js";

/**
 * Test RabbitMQ'sunun yönetim HTTP API'si, yönetici kullanıcıyla. Yalnız test hazırlığı içindir
 * (izin değiştirme, boş vhost açma); test edilen uygulama bu API'yi kullanmaz.
 */
export async function rabbitApi<T = unknown>(method: string, path: string, body?: unknown): Promise<T> {
  const response = await fetch(`${inject("rabbitmqApiUrl")}${path}`, {
    method,
    headers: {
      authorization: `Basic ${Buffer.from(`${RABBIT_ADMIN.user}:${RABBIT_ADMIN.password}`).toString("base64")}`,
      "content-type": "application/json",
    },
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  if (!response.ok) {
    throw new Error(`RabbitMQ API ${method} ${path}: ${response.status} ${await response.text()}`);
  }
  const text = await response.text();
  return (text ? JSON.parse(text) : undefined) as T;
}

interface Permission {
  configure: string;
  write: string;
  read: string;
}

interface TopicPermission {
  exchange: string;
  write: string;
  read: string;
}

/**
 * Hiç topolojisi olmayan yeni bir vhost açar: yönetici her şeye yetkili, iyzico kullanıcısı "/"daki
 * izinlerinin (betiklerin kurduğu configure/write/read) aynısıyla; `override` bunların bir kısmını değiştirir.
 * Konu (topic) izni kopyalanmaz: RabbitMQ onu ancak exchange varken kabul eder (yokken her anahtar serbest).
 * Dönen değer vhost adı ve iki kullanıcının bu vhost'taki AMQP adresi.
 */
export async function createEmptyVhost(name: string, adminUrl: string, iyzicoUrl: string, override: Partial<Permission> = {}) {
  const vhost = encodeURIComponent(name);
  await rabbitApi("PUT", `/vhosts/${vhost}`, {});
  await rabbitApi("PUT", `/permissions/${vhost}/${encodeURIComponent(RABBIT_ADMIN.user)}`, { configure: ".*", write: ".*", read: ".*" });
  const user = encodeURIComponent(RABBIT_IYZICO.user);
  const permission = await rabbitApi<Permission>("GET", `/permissions/%2F/${user}`);
  await rabbitApi("PUT", `/permissions/${vhost}/${user}`, {
    configure: permission.configure,
    write: permission.write,
    read: permission.read,
    ...override,
  });
  return { vhost: name, adminUrl: inVhost(adminUrl, name), iyzicoUrl: inVhost(iyzicoUrl, name) };
}

/** Test vhost'unu siler (yalnız createEmptyVhost'un açtığı geçici vhost'lar için). */
export async function deleteVhost(name: string): Promise<void> {
  await rabbitApi("DELETE", `/vhosts/${encodeURIComponent(name)}`).catch(() => undefined);
}

/** iyzico kullanıcısının payments üzerindeki konu (routing key) iznini okur. */
export async function iyzicoTopicPermission(): Promise<TopicPermission> {
  const all = await rabbitApi<TopicPermission[]>("GET", `/topic-permissions/%2F/${encodeURIComponent(RABBIT_IYZICO.user)}`);
  const payments = all.find((topic) => topic.exchange === "payments");
  if (!payments) {
    throw new Error("iyzico kullanıcısının payments konu izni yok");
  }
  return payments;
}

/** iyzico kullanıcısının payments konu iznini değiştirir (testte "izin düzeltildi" durumu için). */
export async function setIyzicoTopicPermission(topic: TopicPermission): Promise<void> {
  await rabbitApi("PUT", `/topic-permissions/%2F/${encodeURIComponent(RABBIT_IYZICO.user)}`, topic);
}

function inVhost(amqpUrl: string, vhost: string): string {
  const url = new URL(amqpUrl);
  url.pathname = `/${encodeURIComponent(vhost)}`;
  return url.toString();
}
