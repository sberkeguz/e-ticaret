import { GenericContainer, type StartedNetwork, Wait } from "testcontainers";
import { readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";

/**
 * Test RabbitMQ'sunun kullanıcıları. Parolalar yalnızca geçici test kapsayıcısı içindir;
 * gerçek ortam parolalarıyla ilgisi yoktur.
 */
export const RABBIT_ALIAS = "rabbitmq";
export const RABBIT_ADMIN = { user: "rabbitmq", password: "rabbitmq" };
const APP_USERS = {
  CARGO_USER: "cargo",
  CARGO_PASSWORD: "cargo_rabbit_test_password",
  BACKEND_USER: "backend",
  BACKEND_PASSWORD: "backend_rabbit_test_password",
  IYZICO_USER: "iyzico",
  IYZICO_PASSWORD: "iyzico_rabbit_test_password",
  PANEL_USER: "panel",
  PANEL_PASSWORD: "panel_rabbit_test_password",
};
export const RABBIT_IYZICO = { user: APP_USERS.IYZICO_USER, password: APP_USERS.IYZICO_PASSWORD };

/** amqp://host:port adresine kullanıcı adı ve parola ekler. */
export function withCredentials(amqpUrl: string, credentials: { user: string; password: string }): string {
  const url = new URL(amqpUrl);
  url.username = encodeURIComponent(credentials.user);
  url.password = encodeURIComponent(credentials.password);
  return url.toString();
}

/**
 * Depodaki gerçek docker/rabbitmq betiklerini (önce init-cargo-user.sh, sonra init-app-users.sh)
 * compose'daki curl imajıyla, RabbitMQ ile aynı ağda sırayla çalıştırır. Böylece testler üretimdeki
 * kullanıcılar ve izinlerle çalışır. Betik 0 dışında bir kodla çıkarsa hazırlık, betiğin çıktısıyla düşer.
 */
export async function applyRabbitUsers(network: StartedNetwork): Promise<void> {
  for (const script of ["init-cargo-user.sh", "init-app-users.sh"]) {
    await runInitScript(network, script);
  }
}

async function runInitScript(network: StartedNetwork, script: string): Promise<void> {
  const content = readFileSync(fileURLToPath(new URL(`../../../docker/rabbitmq/${script}`, import.meta.url)), "utf8");
  const output: string[] = [];
  let finished;
  try {
    finished = await new GenericContainer("curlimages/curl:8.17.0")
      .withNetwork(network)
      .withCopyContentToContainer([{ content, target: `/init/${script}` }])
      .withEntrypoint(["/bin/sh", `/init/${script}`])
      .withEnvironment({
        RABBITMQ_API: `http://${RABBIT_ALIAS}:15672/api`,
        RABBITMQ_ADMIN_USER: RABBIT_ADMIN.user,
        RABBITMQ_ADMIN_PASSWORD: RABBIT_ADMIN.password,
        ...APP_USERS,
      })
      .withLogConsumer((stream) => stream.on("data", (line: Buffer | string) => output.push(line.toString())))
      .withWaitStrategy(Wait.forOneShotStartup())
      .withStartupTimeout(180_000)
      .start();
  } catch (error) {
    throw new Error(`${script} başarısız: ${output.join("").trim() || (error as Error).message}`, { cause: error });
  }
  await finished.stop();
}
