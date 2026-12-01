import { randomBytes } from "node:crypto";
import { context, metrics, propagation, ROOT_CONTEXT, trace, TraceFlags, type Context } from "@opentelemetry/api";
import { Inject, Injectable, Logger, type OnApplicationBootstrap, type OnModuleDestroy } from "@nestjs/common";
import { type ChannelModel, type ConfirmChannel, connect } from "amqplib";
import pg from "pg";
import { APP_CONFIG, type AppConfig } from "../config.js";
import { PrismaService } from "../prisma.service.js";
import { EVENT_VERSION, PAYMENTS_EXCHANGE } from "./payment-events.js";

const BATCH = 50;
/** Veritabanının "yeni olay var" kanalı (bkz. migration 20261113000000_outbox_notify). */
export const OUTBOX_CHANNEL = "iyzico_outbox";
const LISTEN_RETRY_MS = 5_000;
/** RabbitMQ satırı reddettikten (403) sonra tekrar denemeden önceki bekleme: 5 sn, 30 sn, 2 dk, sonra hep 5 dk. */
export const REFUSED_RETRY_MS = [5_000, 30_000, 120_000, 300_000] as const;
const ACCESS_REFUSED = 403;

interface OutboxRow {
  id: string;
  exchange: string;
  routing_key: string;
  type: string;
  payload: unknown;
  created_at: Date;
  attempts: number;
}

type ChannelError = Error & { code?: number };

/**
 * Outbox'taki olayları RabbitMQ'ya iletir. Her partide:
 *  1. Gönderilebilir satırları kilitler (FOR UPDATE SKIP LOCKED: birden çok kopya çalışsa da çakışmaz),
 *  2. Satır satır yayınlar ve her birinde RabbitMQ'nun "aldım" onayını (publisher confirm) bekler,
 *  3. Onaylananları gönderildi diye işaretler.
 *
 * Sıra: aynı ödeme denemesinin (attempt_id) olayları sırayla (sequence, sonra created_at) gider. Bir satır, denemesinin
 * daha eski gönderilmemiş satırı varken seçilmez; o satır başka kopyada kilitli ya da reddedilip
 * bekliyor olsa bile. Backend eski sıralı olayı atladığı için, geç kalan olay sonrakinin arkasında
 * kalırsa kaybolurdu. Farklı denemeler birbirini beklemez.
 *
 * RabbitMQ bir satırı reddederse (403 ACCESS_REFUSED, ör. izinsiz routing key) bu satırın sorunudur:
 * önceki onaylı satırlar işaretlenir, reddedilen satıra sunucunun sebebi ve next_attempt_at (artan
 * aralık) yazılır, yeni kanalla devam edilir. Satır silinmez, atlanmaz, deneme sınırı yoktur; yalnız
 * kendi denemesinin sonraki olaylarını bekletir. Diğer hatalarda (bağlantı koptu, 404, zaman aşımı)
 * parti geri alınır, next_attempt_at yazılmaz.
 *
 * Tur iki şekilde başlar: veritabanı yeni olay yazıldığını haber verince (LISTEN/NOTIFY, hemen) ve
 * yedek olarak saniyede bir. Haber kaçsa ya da dinleme bağlantısı kopsa da olay en geç 1 sn'de gider.
 *
 * RabbitMQ kapalıysa ya da topoloji yoksa (exchange'i docker/rabbitmq betikleri kurar) satırlar bekler,
 * sonra gönderilir; hiçbir olay kaybolmaz. Onay ile işaretleme arasında süreç ölürse ya da parti geri
 * alınırsa aynı olay bir kez daha gönderilebilir (en az bir kez teslim): dinleyiciler messageId ile ayıklar.
 * Log ve last_error yalnız satır id'si, routing key ve sunucunun sebebini içerir; yükü (payload) asla.
 */
@Injectable()
export class OutboxRelay implements OnApplicationBootstrap, OnModuleDestroy {
  private readonly log = new Logger(OutboxRelay.name);
  private timer: NodeJS.Timeout | undefined;
  private connection: ChannelModel | undefined;
  private channel: ConfirmChannel | undefined;
  /** Sunucunun kanalı kapatma sebebi (ör. 403 ACCESS_REFUSED); onay bekleyen yayın yalnız "channel closed" der. */
  private readonly channelErrors = new WeakMap<ConfirmChannel, ChannelError>();
  private running = false;
  /** Tur sürerken yeni haber geldiyse, tur bitince bir tur daha atılır (yeni satır kaçmasın). */
  private wakeRequested = false;
  private listener: pg.Client | undefined;
  private listenRetry: NodeJS.Timeout | undefined;
  private stopped = false;
  /** Gönderilmemiş en eski satırın yaşı (sn; satır yoksa 0). Her tur sonunda ölçülür; henüz ölçülmediyse undefined. */
  pendingAgeSeconds: number | undefined;
  /** Gönderilmemiş ve next_attempt_at'i dolu (RabbitMQ reddetmiş, tekrar denenmeyi bekleyen) satır sayısı. */
  refusedCount: number | undefined;

  constructor(
    private readonly db: PrismaService,
    @Inject(APP_CONFIG) private readonly config: AppConfig,
  ) {
    // OpenTelemetry ölçümleri (OTLP → Grafana). SDK açık değilse (testler) hiçbir şey yapmaz.
    // Değerler son turdaki ölçümden okunur; henüz ölçülmediyse gönderilmez.
    const meter = metrics.getMeter("iyzico-service");
    meter
      .createObservableGauge("iyzico.outbox.pending.age.seconds", {
        description: "Outbox'ta gönderilmeyi bekleyen en eski olayın yaşı",
        unit: "s",
      })
      .addCallback((result) => {
        if (this.pendingAgeSeconds !== undefined) {
          result.observe(this.pendingAgeSeconds);
        }
      });
    meter
      .createObservableGauge("iyzico.outbox.refused", {
        description: "RabbitMQ'nun reddettiği (403), tekrar denenmeyi bekleyen outbox olayları",
        unit: "{message}",
      })
      .addCallback((result) => {
        if (this.refusedCount !== undefined) {
          result.observe(this.refusedCount);
        }
      });
  }

  onApplicationBootstrap(): void {
    if (!this.config.rabbitmqUrl) {
      this.log.warn("RABBITMQ_URL tanımlı değil: olaylar outbox'ta bekleyecek, gönderilmeyecek.");
      return;
    }
    this.timer = setInterval(() => void this.publishPending(), this.config.outboxIntervalMs);
    if (this.config.outboxListen) {
      void this.listen();
    }
  }

  async onModuleDestroy(): Promise<void> {
    this.stopped = true;
    clearInterval(this.timer);
    clearTimeout(this.listenRetry);
    await this.listener?.end().catch(() => undefined);
    await this.disconnect();
  }

  /** Hemen bir tur atar; tur zaten sürüyorsa bitince bir tur daha atılır. */
  wake(): void {
    if (this.running) {
      this.wakeRequested = true;
      return;
    }
    void this.publishPending();
  }

  /** Veritabanının "yeni olay var" haberini dinler; bağlantı koparsa 5 sn sonra yeniden bağlanır. */
  private async listen(): Promise<void> {
    const client = new pg.Client({ connectionString: this.config.databaseUrl });
    const retry = (reason: string) => {
      if (this.stopped || this.listener !== client) {
        return;
      }
      this.listener = undefined;
      this.log.warn(`Outbox dinleme bağlantısı koptu (${reason}); ${LISTEN_RETRY_MS / 1000} sn sonra yeniden bağlanılacak`);
      void client.end().catch(() => undefined);
      this.listenRetry = setTimeout(() => void this.listen(), LISTEN_RETRY_MS);
    };
    this.listener = client;
    client.on("notification", () => this.wake());
    client.on("error", (error) => retry(error.message));
    client.on("end", () => retry("bağlantı kapandı"));
    try {
      await client.connect();
      await client.query(`LISTEN ${OUTBOX_CHANNEL}`);
      this.log.log("Outbox yeni olayları anında gönderecek (LISTEN/NOTIFY)");
      // Dinleme başlamadan yazılmış olay kalmasın.
      this.wake();
    } catch (error) {
      retry((error as Error).message);
    }
  }

  /** Gönderilebilir bütün olayları gönderir. Gönderilen (onaylanan) satır sayısını döner. */
  async publishPending(): Promise<number> {
    if (this.running) {
      return 0;
    }
    this.running = true;
    let total = 0;
    try {
      // Her parti her denemenin yalnız sıradaki (en eski gönderilmemiş) satırını alır; denemenin bir
      // sonraki satırı sonraki partide gelir. Seçilecek satır kalmayınca tur biter. Reddedilen satır
      // next_attempt_at yüzünden aynı turda yeniden seçilmez; bu yüzden döngü sonludur.
      for (;;) {
        const channel = await this.openChannel();
        const { selected, published } = await this.publishBatch(channel);
        total += published;
        if (selected === 0) {
          break;
        }
      }
    } catch (error) {
      this.log.warn(`Outbox gönderilemedi, sonra tekrar denenecek: ${(error as Error).message}`);
      if (error instanceof PublishFailed) {
        // İşlem geri alındı, kilitler açıldı: hatayı artık satırlara yazabiliriz.
        await this.recordFailure(error.ids, error.cause as Error);
      }
      await this.disconnect();
    } finally {
      await this.measure();
      this.running = false;
      if (this.wakeRequested) {
        this.wakeRequested = false;
        setImmediate(() => void this.publishPending());
      }
    }
    return total;
  }

  /**
   * Bir parti: seçer, satır satır yayınlar. 403 gelirse onaylananları ve reddedilen satırı aynı işlemde
   * kaydeder ve durur (kanalı sunucu kapattı; çağıran yeni kanal açar, kalan satırlar sonraki partide).
   * Başka hata: PublishFailed fırlar, bütün parti geri alınır (onaylananlar yeniden gönderilir).
   */
  private async publishBatch(channel: ConfirmChannel): Promise<{ selected: number; published: number }> {
    return this.db.$transaction(
      async (tx) => {
        // NOT EXISTS, kilitli (başka kopyanın yayınladığı) satırları da görür: SKIP LOCKED o satırı
        // atlasa bile aynı denemenin sonraki satırı, o satır işaretlenene kadar seçilmez.
        // Deneme içindeki sıra önce olayın sequence'ı (geçmiş satırının artan numarası; aynı milisaniyede
        // yazılan ya da saat geri alınınca created_at'i ters düşen olaylar da doğru sıralanır), sonra
        // created_at, id. Sayı olmayan sequence 0 sayılır (eski/bozuk satır relay'i düşürmez).
        const rows = await tx.$queryRaw<OutboxRow[]>`
            SELECT o.id, o.exchange, o.routing_key, o.type, o.payload, o.created_at, o.attempts
            FROM "iyzico"."outbox_messages" o
            WHERE o.published_at IS NULL
              AND (o.next_attempt_at IS NULL OR o.next_attempt_at <= now())
              AND NOT EXISTS (
                SELECT 1 FROM "iyzico"."outbox_messages" p
                WHERE p.attempt_id = o.attempt_id
                  AND p.published_at IS NULL
                  AND (CASE WHEN jsonb_typeof(p.payload -> 'sequence') = 'number' THEN (p.payload ->> 'sequence')::numeric ELSE 0 END,
                       p.created_at, p.id)
                    < (CASE WHEN jsonb_typeof(o.payload -> 'sequence') = 'number' THEN (o.payload ->> 'sequence')::numeric ELSE 0 END,
                       o.created_at, o.id))
            ORDER BY o.created_at, o.id
            LIMIT ${BATCH}
            FOR UPDATE OF o SKIP LOCKED`;
        if (rows.length === 0) {
          return { selected: 0, published: 0 };
        }
        const confirmed: string[] = [];
        let refused: { row: OutboxRow; reason: string } | undefined;
        for (const row of rows) {
          try {
            await this.publishOne(channel, row);
          } catch (error) {
            const closedBy = this.channelErrors.get(channel);
            if (closedBy?.code !== ACCESS_REFUSED) {
              throw new PublishFailed(rows.map((each) => each.id), closedBy ?? (error as Error));
            }
            refused = { row, reason: closedBy.message };
            break;
          }
          confirmed.push(row.id);
        }
        if (confirmed.length > 0) {
          await tx.outboxMessage.updateMany({
            where: { id: { in: confirmed } },
            data: { publishedAt: new Date(), attempts: { increment: 1 } },
          });
          this.log.log(`${confirmed.length} olay RabbitMQ'ya gönderildi`);
        }
        if (refused) {
          const delayMs = REFUSED_RETRY_MS[Math.min(refused.row.attempts, REFUSED_RETRY_MS.length - 1)];
          await tx.$executeRaw`
              UPDATE "iyzico"."outbox_messages"
              SET attempts = attempts + 1,
                  last_error = ${refused.reason.slice(0, 500)},
                  next_attempt_at = clock_timestamp() + make_interval(secs => ${delayMs / 1000}::float8)
              WHERE id = ${refused.row.id}::uuid`;
          this.log.warn(`Outbox olayı ${refused.row.id} (${refused.row.routing_key}) RabbitMQ tarafından reddedildi; `
            + `${delayMs / 1000} sn sonra tekrar denenecek, aynı denemenin sonraki olayları bekler: ${refused.reason}`);
        }
        return { selected: rows.length, published: confirmed.length };
      },
      { timeout: 30_000 },
    );
  }

  /** Tek satırı yayınlar ve RabbitMQ'nun onayını bekler. */
  private async publishOne(channel: ConfirmChannel, row: OutboxRow): Promise<void> {
    // Olay, ödemeyi başlatan isteğin izine (trace) bağlanır: Grafana'da "istek → iyzico →
    // olay → backend dinleyicisi" tek zincir görünür. Olay geç (ör. 1 dk sonra) yayınlansa da.
    const parent = traceContextOf(row.payload);
    const headers: Record<string, string | number> = { "x-event-version": EVENT_VERSION, ...traceHeaders(parent) };
    context.with(parent, () =>
      channel.publish(row.exchange, row.routing_key, Buffer.from(JSON.stringify(row.payload)), {
        messageId: row.id,
        type: row.type,
        contentType: "application/json",
        persistent: true, // RabbitMQ yeniden başlasa da kaybolmaz
        timestamp: Math.floor(row.created_at.getTime() / 1000),
        headers,
      }),
    );
    await channel.waitForConfirms();
  }

  private async recordFailure(ids: string[], error: Error): Promise<void> {
    await this.db.outboxMessage
      .updateMany({ where: { id: { in: ids } }, data: { attempts: { increment: 1 }, lastError: error.message.slice(0, 500) } })
      .catch(() => undefined);
  }

  /** Ölçümler için: gönderilmemiş en eski satırın yaşı ve reddedilip bekleyen satır sayısı. */
  private async measure(): Promise<void> {
    try {
      const [row] = await this.db.$queryRaw<{ age: number; refused: number }[]>`
          SELECT COALESCE(EXTRACT(EPOCH FROM (now() - min(created_at))), 0)::float8 AS age,
                 (count(*) FILTER (WHERE next_attempt_at IS NOT NULL))::int AS refused
          FROM "iyzico"."outbox_messages"
          WHERE published_at IS NULL`;
      this.pendingAgeSeconds = Math.max(0, row.age);
      this.refusedCount = row.refused;
    } catch {
      /* veritabanı geçici kapalı: ölçüm bir sonraki turda */
    }
  }

  /**
   * Bağlantıyı ve kanalı gerektiğinde açar. payments exchange'inin varlığını yalnız pasif kontrol eder
   * (topolojiyi docker/rabbitmq betikleri kurar, servis hiçbir şey tanımlamaz). Exchange yoksa (404) ya
   * da kontrol reddedilirse (403) hata fırlar: bu satırın değil kurulumun sorunudur; çağıran bağlantıyı
   * kapatır, satırlara hiçbir şey yazılmaz, satırlar bekler.
   */
  private async openChannel(): Promise<ConfirmChannel> {
    if (this.channel) {
      return this.channel;
    }
    let connection = this.connection;
    if (!connection) {
      const opened = await connect(this.config.rabbitmqUrl);
      opened.on("error", (error: Error) => this.log.warn(`RabbitMQ bağlantı hatası: ${error.message}`));
      opened.on("close", () => {
        if (this.connection === opened) {
          this.connection = undefined;
          this.channel = undefined;
        }
      });
      this.connection = opened;
      connection = opened;
      this.log.log("RabbitMQ bağlantısı kuruldu");
    }
    const channel = await connection.createConfirmChannel();
    channel.on("error", (error: ChannelError) => {
      this.channelErrors.set(channel, error);
      this.log.warn(`RabbitMQ kanalı kapandı: ${error.message}`);
    });
    channel.on("close", () => {
      if (this.channel === channel) {
        this.channel = undefined;
      }
    });
    await channel.checkExchange(PAYMENTS_EXCHANGE);
    this.channel = channel;
    return channel;
  }

  private async disconnect(): Promise<void> {
    const connection = this.connection;
    this.connection = undefined;
    this.channel = undefined;
    await connection?.close().catch(() => undefined);
  }
}

/** Yayın 403 dışı bir sebeple başarısız oldu; hangi satırların etkilendiğini taşır. */
class PublishFailed extends Error {
  constructor(
    readonly ids: string[],
    cause: Error,
  ) {
    super(cause.message, { cause });
  }
}

const TRACE_ID = /^[0-9a-f]{32}$/;

/** Olaydaki traceId'den, OpenTelemetry'nin devam ettirebileceği bir üst bağlam üretir. */
export function traceContextOf(payload: unknown): Context {
  const traceId = (payload as { traceId?: unknown } | null)?.traceId;
  if (typeof traceId !== "string" || !TRACE_ID.test(traceId) || /^0+$/.test(traceId)) {
    return ROOT_CONTEXT;
  }
  return trace.setSpanContext(ROOT_CONTEXT, {
    traceId,
    spanId: randomBytes(8).toString("hex"),
    traceFlags: TraceFlags.SAMPLED,
    isRemote: true,
  });
}

/**
 * Mesaja konacak W3C traceparent başlığı. OpenTelemetry açıksa amqplib izlemesi bunu kendi
 * span'iyle günceller; kapalıysa da başlık gider, backend aynı traceId ile log yazar.
 */
export function traceHeaders(parent: Context): Record<string, string> {
  const headers: Record<string, string> = {};
  propagation.inject(parent, headers);
  const span = trace.getSpanContext(parent);
  if (!headers.traceparent && span) {
    headers.traceparent = `00-${span.traceId}-${span.spanId}-01`;
  }
  return headers;
}
