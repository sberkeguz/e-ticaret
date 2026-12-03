using CargoService.Configuration;
using CargoService.Data;
using CargoService.Shipping;
using Microsoft.EntityFrameworkCore;
using Microsoft.Extensions.Options;

namespace CargoService.Carriers.Fake;

/// <summary>
/// GEÇİCİ: gerçek kargo firması bağlanınca bu sınıf, Program.cs'teki kaydı, Carrier:Fake:AutoDeliverAfter
/// ayarı ve docker-compose'daki satırı silinir (auto_deliver_at sütunu zararsız kalabilir).
///
/// Sahte firmada otomatik teslim: <see cref="Interval"/> (2 sn) aralıkla, tek bir UPDATE ile şu koşulların
/// hepsini sağlayan firma satırlarından en eski zamanlı en fazla <see cref="BatchSize"/> (100) tanesini
/// DELIVERED yapar; kalanlar sonraki turda alınır. Satırlar <c>FOR UPDATE SKIP LOCKED</c> ile seçilir:
/// o an başka bir işlemin (ikinci servis kopyası, test ucu) kilitlediği satır bu turda atlanır.
/// Seçim koşulu kısmi index'in (<c>auto_deliver_at IS NOT NULL AND status IN ('CREATED','IN_TRANSIT')</c>)
/// koşulunu birebir içerir.
///  - <c>auto_deliver_at</c> dolu ve zamanı gelmiş (ayar kapalıyken açılan gönderilerde NULL'dır, dokunulmaz),
///  - firmadaki durumu CREATED ya da IN_TRANSIT (DELIVERY_FAILED ya da DELIVERED olana dokunulmaz),
///  - <c>cargo.shipments</c>'ta aynı takip numarasıyla CREATED ya da IN_TRANSIT bir gönderi var (gönderi
///    henüz takip numarası almadıysa satır bekler, sonraki turlarda yeniden bakılır).
/// Sonra çevrilen her takip numarası için <see cref="TrackingPoller.PollNowAsync"/> çağrılır; durum geçişi
/// ve shipment.delivered olayı oradaki mevcut yoldan yazılır. PollNow başarısız olursa firma satırı zaten
/// DELIVERED'dır ve periyodik takip turu aynı durumu alır. Firma satırı bir kez çevrildiği için ikinci
/// tur ikinci olay üretmez.
/// Yalnızca Provider=Fake ve AutoDeliverAfter verilmişken kaydedilir (<see cref="IsEnabled"/>); arka plan
/// döngüsü <c>Workers:Enabled=false</c> iken çalışmaz (testler <see cref="RunOnceAsync"/> çağırır).
/// </summary>
public sealed class FakeAutoDelivery(
    IServiceScopeFactory scopes,
    TrackingPoller poller,
    IOptions<CargoOptions> options,
    ILogger<FakeAutoDelivery> logger) : BackgroundService
{
    public static readonly TimeSpan Interval = TimeSpan.FromSeconds(2);

    /// <summary>Bir turda çevrilen en fazla satır; kalanlar sonraki turda (2 sn sonra) alınır.</summary>
    public const int BatchSize = 100;

    public static bool IsEnabled(CarrierSettings carrier) => carrier.IsFake && carrier.Fake.AutoDeliverAfter is not null;

    protected override Task ExecuteAsync(CancellationToken stoppingToken) =>
        options.Value.Workers.Enabled
            ? WorkerLoop.RunAsync("Otomatik teslim (GEÇİCİ)", RunOnceAsync,
                ct => Task.Delay(Interval, ct), logger, stoppingToken)
            : Task.CompletedTask;

    /// <summary>Zamanı gelmiş gönderileri firmada DELIVERED yapar ve hemen sorgular; çevrilen sayıyı döner.</summary>
    public async Task<int> RunOnceAsync(CancellationToken ct)
    {
        List<string> delivered;
        await using (var scope = scopes.CreateAsyncScope())
        {
            var db = scope.ServiceProvider.GetRequiredService<CargoDbContext>();
            var now = DateTimeOffset.UtcNow;
            var rows = await db.FakeCarrierShipments.FromSql($"""
                UPDATE cargo.fake_carrier_shipments f SET status = 'DELIVERED', updated_at = {now}
                WHERE f.idempotency_key IN (
                    SELECT c.idempotency_key FROM cargo.fake_carrier_shipments c
                    WHERE c.auto_deliver_at IS NOT NULL
                      AND c.status IN ('CREATED', 'IN_TRANSIT')
                      AND c.auto_deliver_at <= {now}
                      AND EXISTS (
                          SELECT 1 FROM cargo.shipments s
                          WHERE s.tracking_number = c.tracking_number
                            AND s.status IN ('CREATED', 'IN_TRANSIT'))
                    ORDER BY c.auto_deliver_at
                    LIMIT {BatchSize}
                    FOR UPDATE SKIP LOCKED)
                  AND f.status IN ('CREATED', 'IN_TRANSIT')
                RETURNING f.*
                """).AsNoTracking().ToListAsync(ct);
            delivered = rows.Select(f => f.TrackingNumber).ToList();
        }

        foreach (var trackingNumber in delivered)
        {
            logger.LogInformation("GEÇİCİ otomatik teslim: takip no {TrackingNumber} firmada DELIVERED yapıldı", trackingNumber);
            await poller.PollNowAsync(trackingNumber, ct);
        }
        return delivered.Count;
    }
}
