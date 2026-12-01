import { PostgreSqlContainer, type StartedPostgreSqlContainer } from "@testcontainers/postgresql";
import { RabbitMQContainer, type StartedRabbitMQContainer } from "@testcontainers/rabbitmq";
import { execSync } from "node:child_process";
import { Network, type StartedNetwork } from "testcontainers";
import type { TestProject } from "vitest/node";
import { applyRabbitUsers, RABBIT_ADMIN, RABBIT_ALIAS, RABBIT_IYZICO, withCredentials } from "./rabbit-users.js";

/**
 * Testler gerçek Postgres ve gerçek RabbitMQ'da çalışır: kısıtlar, kilitler ve onaylar gerçekten devrede.
 * RabbitMQ kullanıcıları ve izinleri depodaki docker/rabbitmq betikleriyle, üretimdeki gibi kurulur.
 */
let network: StartedNetwork;
let postgres: StartedPostgreSqlContainer;
let rabbitmq: StartedRabbitMQContainer;

export async function setup(project: TestProject): Promise<void> {
  network = await new Network().start();
  [postgres, rabbitmq] = await Promise.all([
    new PostgreSqlContainer("postgres:17-alpine").start(),
    // Betikler yönetim HTTP API'sini kullanır: management imajı ve sabit bir yönetici gerekir.
    new RabbitMQContainer("rabbitmq:4-management-alpine")
      .withEnvironment({ RABBITMQ_DEFAULT_USER: RABBIT_ADMIN.user, RABBITMQ_DEFAULT_PASS: RABBIT_ADMIN.password })
      .withNetwork(network)
      .withNetworkAliases(RABBIT_ALIAS)
      .start(),
  ]);
  await applyRabbitUsers(network);
  const databaseUrl = `${postgres.getConnectionUri()}?schema=iyzico`;
  execSync("npx prisma migrate deploy", { env: { ...process.env, DATABASE_URL: databaseUrl }, stdio: "inherit" });
  project.provide("databaseUrl", databaseUrl);
  // Yönetici: test hazırlığı ve doğrulama. iyzico: test edilen uygulamanın üretimdeki dar izinli kullanıcısı.
  project.provide("rabbitmqUrl", withCredentials(rabbitmq.getAmqpUrl(), RABBIT_ADMIN));
  project.provide("iyzicoRabbitmqUrl", withCredentials(rabbitmq.getAmqpUrl(), RABBIT_IYZICO));
  // Yönetim HTTP API'si (yönetici): izin değiştirme ve boş vhost gibi test hazırlıkları için.
  project.provide("rabbitmqApiUrl", `http://${rabbitmq.getHost()}:${rabbitmq.getMappedPort(15672)}/api`);
}

export async function teardown(): Promise<void> {
  await Promise.all([postgres?.stop(), rabbitmq?.stop()]);
  await network?.stop();
}

declare module "vitest" {
  export interface ProvidedContext {
    databaseUrl: string;
    /** Yönetici kullanıcı: yalnızca test hazırlığı ve doğrulama için. */
    rabbitmqUrl: string;
    /** init-app-users.sh'nin kurduğu dar izinli iyzico kullanıcısı: test edilen uygulama bununla bağlanır. */
    iyzicoRabbitmqUrl: string;
    /** RabbitMQ yönetim HTTP API'si (http://host:port/api); yönetici bilgileriyle kullanılır. */
    rabbitmqApiUrl: string;
  }
}
