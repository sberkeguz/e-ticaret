using CargoService.Carriers.Fake;
using CargoService.Configuration;
using CargoService.Data;
using CargoService.Messaging;
using CargoService.Shipping;
using CargoService.Tests.Infrastructure;
using Microsoft.Extensions.DependencyInjection;
using static CargoService.Tests.Infrastructure.Shipments;

namespace CargoService.Tests;

/// <summary>
/// GEÇİCİ otomatik teslim (Carrier:Fake:AutoDeliverAfter): sahte firmada açılan gönderi, süre dolunca
/// firmada DELIVERED olur ve mevcut takip sorgusu yoluyla shipment.delivered çıkar. Süre, testte
/// auto_deliver_at veritabanında geriye çekilerek "doldurulur".
/// </summary>
[Collection("Integration")]
public sealed class FakeAutoDeliveryTests(ContainersFixture containers)
{
    private const string AutoDeliverAfterKey = "Carrier:Fake:AutoDeliverAfter";

    private TestApp App(string? autoDeliverAfter = "00:00:20") => TestApp.For(containers,
        autoDeliverAfter is null ? FastSettings() : FastSettings(new() { [AutoDeliverAfterKey] = autoDeliverAfter }));

    private static async Task<(long OrderId, string TrackingNumber)> CreatedAsync(TestApp app)
    {
        await DrainAsync(app);
        var orderId = await RequestAsync(app);
        await RunWorkerAsync(app);
        var shipment = await GetAsync(app, orderId);
        Assert.Equal(ShipmentStatus.Created, shipment.Status);
        return (orderId, shipment.TrackingNumber!);
    }

    private static Task<int> RunAutoDeliveryAsync(TestApp app) =>
        app.Services.GetRequiredService<FakeAutoDelivery>().RunOnceAsync(Ct);

    private Task<DateTime?> AutoDeliverAtAsync(string trackingNumber) => Db.ScalarAsync<DateTime?>(containers,
        "SELECT auto_deliver_at FROM cargo.fake_carrier_shipments WHERE tracking_number = $1", trackingNumber);

    private Task<string?> CarrierStatusAsync(string trackingNumber) => Db.ScalarAsync<string>(containers,
        "SELECT status FROM cargo.fake_carrier_shipments WHERE tracking_number = $1", trackingNumber);

    /// <summary>Süreyi "doldurur": auto_deliver_at'i geçmişe çeker.</summary>
    private Task BackdateAsync(string trackingNumber) => Db.ExecuteAsync(containers,
        "UPDATE cargo.fake_carrier_shipments SET auto_deliver_at = now() - interval '1 second' WHERE tracking_number = $1",
        trackingNumber);

    [Fact]
    public async Task Ayar_açıkken_süre_dolunca_firma_DELIVERED_olur_ve_shipment_delivered_çıkar()
    {
        await using var app = App();
        var before = DateTime.UtcNow;
        var (orderId, trackingNumber) = await CreatedAsync(app);
        var after = DateTime.UtcNow;

        var autoDeliverAt = await AutoDeliverAtAsync(trackingNumber);
        Assert.NotNull(autoDeliverAt);
        Assert.InRange(autoDeliverAt.Value, before.AddSeconds(20).AddMilliseconds(-1), after.AddSeconds(20));

        // Süre dolmadan çevrilmez.
        await RunAutoDeliveryAsync(app);
        Assert.Equal(ShipmentStatus.Created, (await GetAsync(app, orderId)).Status);
        Assert.Equal("CREATED", await CarrierStatusAsync(trackingNumber));

        await BackdateAsync(trackingNumber);
        Assert.True(await RunAutoDeliveryAsync(app) >= 1);

        Assert.Equal("DELIVERED", await CarrierStatusAsync(trackingNumber));
        var delivered = await GetAsync(app, orderId);
        Assert.Equal(ShipmentStatus.Delivered, delivered.Status);
        Assert.NotNull(delivered.DeliveredAt);
        Assert.Equal(2, delivered.EventSequence);
        var events = await EventsAsync(containers, orderId);
        Assert.Equal([CargoTopology.ShipmentCreated, CargoTopology.ShipmentDelivered], events.Select(e => e.RoutingKey));
        Assert.Equal([1, 2], events.Select(e => e.Payload.GetProperty("sequence").GetInt32()));
    }

    [Fact]
    public async Task Ayar_kapalıyken_iş_kayıtlı_değildir_ve_sütun_NULL_kalır()
    {
        await using var app = App(autoDeliverAfter: null);
        var (orderId, trackingNumber) = await CreatedAsync(app);

        Assert.Null(app.Services.GetService<FakeAutoDelivery>());
        Assert.Null(await AutoDeliverAtAsync(trackingNumber));
        Assert.Equal(ShipmentStatus.Created, (await GetAsync(app, orderId)).Status);
        Assert.Single(await EventsAsync(containers, orderId));
    }

    [Fact]
    public async Task Özellik_açılmadan_önce_oluşan_NULL_satır_değişmez()
    {
        long orderId;
        string trackingNumber;
        await using (var oldApp = App(autoDeliverAfter: null))
        {
            (orderId, trackingNumber) = await CreatedAsync(oldApp);
        }

        await using var app = App();
        await RunAutoDeliveryAsync(app);

        Assert.Null(await AutoDeliverAtAsync(trackingNumber));
        Assert.Equal("CREATED", await CarrierStatusAsync(trackingNumber));
        Assert.Equal(ShipmentStatus.Created, (await GetAsync(app, orderId)).Status);
        Assert.Single(await EventsAsync(containers, orderId));
    }

    [Fact]
    public async Task DELIVERY_FAILED_gönderi_otomatik_teslim_edilmez()
    {
        await using var app = App();
        var (orderId, trackingNumber) = await CreatedAsync(app);
        Assert.True(await app.Services.GetRequiredService<FakeCarrierGateway>()
            .SetStatusAsync(trackingNumber, ShipmentStatus.DeliveryFailed, Ct));
        await app.Services.GetRequiredService<TrackingPoller>().PollNowAsync(trackingNumber, Ct);
        Assert.Equal(ShipmentStatus.DeliveryFailed, (await GetAsync(app, orderId)).Status);

        await BackdateAsync(trackingNumber);
        await RunAutoDeliveryAsync(app);

        Assert.Equal("DELIVERY_FAILED", await CarrierStatusAsync(trackingNumber));
        var shipment = await GetAsync(app, orderId);
        Assert.Equal(ShipmentStatus.DeliveryFailed, shipment.Status);
        Assert.Equal(2, shipment.EventSequence);
    }

    [Fact]
    public async Task Gönderi_henüz_CREATED_değilken_çevrilmez_sonraki_turda_çevrilir()
    {
        await using var app = App();
        await DrainAsync(app);
        var orderId = await RequestAsync(app);
        // Firmada açılır ama yanıt gelmez: cargo.shipments SENDING'de, takip numarası yok.
        Fault(app, FakeFailMode.TimeoutAfterCreate);
        await RunWorkerAsync(app);
        Assert.Equal(ShipmentStatus.Sending, (await GetAsync(app, orderId)).Status);
        var trackingNumber = (await Db.ScalarAsync<string>(containers,
            "SELECT tracking_number FROM cargo.fake_carrier_shipments WHERE idempotency_key = $1", $"order-{orderId}"))!;
        await BackdateAsync(trackingNumber);

        await RunAutoDeliveryAsync(app);

        Assert.Equal("CREATED", await CarrierStatusAsync(trackingNumber));
        Assert.Equal(ShipmentStatus.Sending, (await GetAsync(app, orderId)).Status);

        // Uzlaştırıcı gönderiyi firmada bulur (CREATED); sonraki tur teslim eder.
        await RunReconcilerAsync(app);
        Assert.Equal(ShipmentStatus.Created, (await GetAsync(app, orderId)).Status);
        await RunAutoDeliveryAsync(app);

        Assert.Equal("DELIVERED", await CarrierStatusAsync(trackingNumber));
        Assert.Equal(ShipmentStatus.Delivered, (await GetAsync(app, orderId)).Status);
        Assert.Equal(
            [CargoTopology.ShipmentCreated, CargoTopology.ShipmentDelivered],
            (await EventsAsync(containers, orderId)).Select(e => e.RoutingKey));
    }

    [Fact]
    public async Task Bir_tur_en_fazla_BatchSize_gönderi_çevirir_kalanlar_sonraki_turda()
    {
        await using var app = App();
        _ = app.Services; // host açılır, migration'lar uygulanır (SQL'den önce tablolar olsun)
        var trackingNumbers = new List<string>();
        for (var i = 0; i <= FakeAutoDelivery.BatchSize; i++)
        {
            var trackingNumber = $"TKL{NewOrderId()}";
            await InsertAsync(containers, "CREATED", trackingNumber: trackingNumber, eventSequence: 1);
            await Db.ExecuteAsync(containers,
                "INSERT INTO cargo.fake_carrier_shipments (idempotency_key, tracking_number, status, created_at, updated_at, auto_deliver_at) " +
                "VALUES ($1, $2, 'CREATED', now(), now(), now() - interval '1 second')",
                $"limit-{trackingNumber}", trackingNumber);
            trackingNumbers.Add(trackingNumber);
        }

        // Zamanı gelmiş en az BatchSize+1 satır var: ilk tur tam BatchSize çevirir.
        Assert.Equal(FakeAutoDelivery.BatchSize, await RunAutoDeliveryAsync(app));

        while (await RunAutoDeliveryAsync(app) > 0)
        {
        }
        foreach (var trackingNumber in trackingNumbers)
        {
            Assert.Equal("DELIVERED", await CarrierStatusAsync(trackingNumber));
        }
    }

    [Fact]
    public async Task Yolda_olan_gönderi_teslim_edilir_ikinci_tur_ikinci_olay_üretmez()
    {
        await using var app = App();
        var (orderId, trackingNumber) = await CreatedAsync(app);
        Assert.True(await app.Services.GetRequiredService<FakeCarrierGateway>()
            .SetStatusAsync(trackingNumber, ShipmentStatus.InTransit, Ct));
        await app.Services.GetRequiredService<TrackingPoller>().PollNowAsync(trackingNumber, Ct);
        Assert.Equal(ShipmentStatus.InTransit, (await GetAsync(app, orderId)).Status);
        await BackdateAsync(trackingNumber);

        await RunAutoDeliveryAsync(app);
        await RunAutoDeliveryAsync(app);

        var shipment = await GetAsync(app, orderId);
        Assert.Equal(ShipmentStatus.Delivered, shipment.Status);
        Assert.Equal(3, shipment.EventSequence);
        var events = await EventsAsync(containers, orderId);
        Assert.Equal(
            [CargoTopology.ShipmentCreated, CargoTopology.ShipmentInTransit, CargoTopology.ShipmentDelivered],
            events.Select(e => e.RoutingKey));
        Assert.Equal([1, 2, 3], events.Select(e => e.Payload.GetProperty("sequence").GetInt32()));
    }
}
