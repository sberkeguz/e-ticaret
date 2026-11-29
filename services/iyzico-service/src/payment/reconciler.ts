import { Inject, Injectable, Logger, type OnApplicationBootstrap, type OnModuleDestroy } from "@nestjs/common";
import { metrics } from "@opentelemetry/api";
import type { AttemptStatus } from "../attempt/attempt-status.js";
import { AttemptStore } from "../attempt/attempt.store.js";
import { APP_CONFIG, type AppConfig } from "../config.js";
import { PaymentAttemptService } from "./payment-attempt.service.js";

/**
 * Bir deneme bu durumda bu kadar süre kaldıysa takılmış sayılır.
 * iyzico çağrısının zaman aşımı 60 sn; 3 dk dolduysa o çağrı artık sürmüyordur.
 */
export const STUCK_AFTER_MS: Record<"CREATED" | "SENT" | "CONFIRM_SENT" | "AWAITING_3DS" | "VERIFYING", number> = {
  CREATED: 3 * 60_000,
  SENT: 3 * 60_000,
  CONFIRM_SENT: 3 * 60_000,
  AWAITING_3DS: 15 * 60_000,
  /** VERIFYING her turda iyzico'ya sorulur; yeni girmiş olanı bir dakika bekletiriz. */
  VERIFYING: 60_000,
};

/**
 * İzleme bitişinin (form ömrü) üzerinden bu kadar süre geçtiği hâlde hâlâ izlenen form "sonucu uzun
 * süredir kesinleşmeyen" sayılır: iyzico ne "kayıt yok" ne "ödendi" diyor, admin bakmalı.
 */
export const FORM_WATCH_OVERDUE_AFTER_MS = 60 * 60_000;

export interface ReconcileSummary {
  checked: number;
  resolved: number;
}

/**
 * Mutabakat işi: dakikada bir, ara durumda takılan denemeleri sonuca bağlar.
 *  - CREATED (istek hiç gitmedi)          → FAILED
 *  - SENT/CONFIRM_SENT (cevap kayboldu)   → VERIFYING → iyzico'ya sor
 *  - AWAITING_3DS, kartlı 3D (SMS ekranı bırakıldı) → FAILED
 *  - AWAITING_3DS, Ödeme Formu            → iyzico'ya sor (bkz. settleFormOutcome); belirsizse beklenir
 *  - VERIFYING (sonuç belirsiz)           → iyzico'ya sor
 *  - İzlenen form (FAILED + formWatchUntil) → iyzico'ya sor; geç ödendiyse SUCCEEDED/VERIFYING.
 *    Ödenmiş ama siparişin başka ödemesi yüzünden ikisi de yapılamıyorsa FAILED kalır, PaymentExtraCharged
 *    bir kez yayınlanır ve izleme sürer. Dönüşümlü sorulur (bkz. AttemptStore.findWatchedForms); uzun süre kesinleşmeyenler
 *    iyzico.form_watch.overdue ölçümüyle Grafana'ya gider.
 * Sonuçlar olay olarak yayınlanır. Otomatik iade YOK: aynı sipariş için ikinci başarılı ödeme
 * VERIFYING olarak yayınlanır, backend admin uyarısı açar; iade admin kararıyla yapılır.
 */
@Injectable()
export class Reconciler implements OnApplicationBootstrap, OnModuleDestroy {
  private readonly log = new Logger(Reconciler.name);
  private timer: NodeJS.Timeout | undefined;
  private running = false;
  /** Son mutabakat turunda sayılan, sonucu uzun süredir kesinleşmeyen izlenen form sayısı (henüz sayılmadıysa undefined). */
  overdueWatchedForms: number | undefined;

  constructor(
    private readonly store: AttemptStore,
    private readonly payments: PaymentAttemptService,
    @Inject(APP_CONFIG) private readonly config: AppConfig,
  ) {
    // OpenTelemetry ölçümü (OTLP → Grafana). SDK açık değilse (testler) hiçbir şey yapmaz.
    // Değer veritabanından değil, son turdaki sayımdan okunur; henüz sayılmadıysa gönderilmez.
    metrics.getMeter("iyzico-service")
      .createObservableGauge("iyzico.form_watch.overdue", {
        description: "İzleme bitişinden 1 saatten fazla geçmiş, sonucu hâlâ kesinleşmeyen izlenen ödeme formları",
        unit: "{form}",
      })
      .addCallback((result) => {
        if (this.overdueWatchedForms !== undefined) {
          result.observe(this.overdueWatchedForms);
        }
      });
  }

  onApplicationBootstrap(): void {
    if (this.config.reconcileIntervalMs > 0) {
      this.timer = setInterval(() => void this.runOnce(), this.config.reconcileIntervalMs);
    }
  }

  onModuleDestroy(): void {
    clearInterval(this.timer);
  }

  async runOnce(now: Date = new Date()): Promise<ReconcileSummary> {
    if (this.running) {
      return { checked: 0, resolved: 0 };
    }
    this.running = true;
    try {
      const olderThan = Object.fromEntries(
        Object.entries(STUCK_AFTER_MS).map(([status, ms]) => [status, new Date(now.getTime() - ms)]),
      ) as Partial<Record<AttemptStatus, Date>>;
      const stuck = await this.store.findStuck(olderThan);
      let resolved = 0;
      for (const attempt of stuck) {
        try {
          const after = await this.payments.recoverStuck(attempt);
          if (after.status !== attempt.status) {
            resolved++;
            this.log.log(`Mutabakat: deneme ${attempt.id} (sipariş ${attempt.orderId}) ${attempt.status} → ${after.status}`);
          }
        } catch (error) {
          this.log.warn(`Mutabakat: deneme ${attempt.id} çözülemedi: ${(error as Error).message}`);
        }
      }
      // Yerine yeni deneme geçmiş ama hâlâ ödenebilir olabilecek formlar.
      const watched = await this.store.findWatchedForms();
      for (const form of watched) {
        try {
          const after = await this.payments.watchSupersededForm(form, now);
          if (after.status !== form.status) {
            resolved++;
            this.log.log(`Mutabakat: izlenen form ${form.id} (sipariş ${form.orderId}) ${form.status} → ${after.status}`);
          }
        } catch (error) {
          this.log.warn(`Mutabakat: izlenen form ${form.id} sorulamadı: ${(error as Error).message}`);
        }
      }
      await this.countOverdueWatchedForms(now);
      return { checked: stuck.length + watched.length, resolved };
    } finally {
      this.running = false;
    }
  }

  private async countOverdueWatchedForms(now: Date): Promise<void> {
    try {
      this.overdueWatchedForms = await this.store.countOverdueWatchedForms(new Date(now.getTime() - FORM_WATCH_OVERDUE_AFTER_MS));
      if (this.overdueWatchedForms > 0) {
        this.log.warn(`Sonucu uzun süredir kesinleşmeyen ${this.overdueWatchedForms} izlenen ödeme formu var`);
      }
    } catch (error) {
      this.log.warn(`Mutabakat: izlenen form sayımı yapılamadı: ${(error as Error).message}`);
    }
  }
}
