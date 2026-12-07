using System.Net;
using System.Net.Http.Json;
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
/// QA: GEÇİCİ otomatik teslimi (Carrier:Fake:AutoDeliverAfter) eşzamanlılık, arıza, yeniden başlatma ve
/// log açısından zorlar. Her senaryoda değişmez: bir gönderi için en fazla bir shipment.delivered olayı,
/// olay sıra numaraları 1..n kesintisiz ve shipments.event_sequence = n.
/// </summary>
[Collection("Integration")]
public sealed class FakeAutoDeliveryQaTests(ContainersFixture containers)
{
    private const string AutoDeliverAfterKey = "Carrier:Fake:AutoDeliverAfter";

    private TestApp App(string? autoDeliverAfter = "00:00:20", Dictionary<string, string?>? extra = null, LogCapture? logs = null)
    {
        var settings = FastSettings(extra);
        if (autoDeliverAfter is not null)
        {
            settings[AutoDeliverAfterKey] = autoDeliverAfter;
        }
        return TestApp.For(containers, settings, logs);
    }

    private static async Task<(long OrderId, string TrackingNumber)> CreatedAsync(TestApp app)
    {
        var orderId = await RequestAsync(app);
        await RunWorkerAsync(app);
        var shipment = await GetAsync(app, orderId);
        Assert.Equal(ShipmentStatus.Created, shipment.Status);
        return (orderId, shipment.TrackingNumber!);
    }

    private static Task<int> RunAutoDeliveryAsync(TestApp app, CancellationToken? ct = null) =>
        app.Services.GetRequiredService<FakeAutoDelivery>().RunOnceAsync(ct ?? Ct);

    private Task<string?> CarrierStatusAsync(string trackingNumber) => Db.ScalarAsync<string>(containers,
        "SELECT status FROM cargo.fake_carrier_shipments WHERE tracking_number = $1", trackingNumber);

    private Task BackdateAsync(string trackingNumber) => Db.ExecuteAsync(containers,
        "UPDATE cargo.fake_carrier_shipments SET auto_deliver_at = now() - interval '1 second' WHERE tracking_number = $1",
        trackingNumber);

    /// <summary>Olaylar kesintisiz 1..n, event_sequence = n ve en fazla bir delivered olayı.</summary>
    private async Task AssertEventsConsistentAsync(TestApp app, long orderId)
    {
        var events = await EventsAsync(containers, orderId);
        var shipment = await GetAsync(app, orderId);
        Assert.Equal(Enumerable.Range(1, events.Count), events.Select(e => e.Payload.GetProperty("sequence").GetInt32()));
        Assert.Equal(events.Count, shipment.EventSequence);
        Assert.True(events.Count(e => e.RoutingKey == CargoTopology.ShipmentDelivered) <= 1,
            $"Sipariş {orderId} için birden fazla shipment.delivered: {string.Join(", ", events.Select(e => e.RoutingKey))}");
        Assert.Equal(events.Select(e => e.RoutingKey).Distinct().Count(), events.Count);
    }

    [Fact]
    public async Task İki_servis_kopyası_ve_takip_turu_aynı_anda_çalışınca_her_gönderi_için_tek_delivered_olayı_çıkar()
    {
        await using var app1 = App();
        await using var app2 = App();
        await DrainAsync(app1);
        var created = new List<(long OrderId, string TrackingNumber)>();
        for (var i = 0; i < 6; i++)
        {
            created.Add(await CreatedAsync(app1));
        }
        foreach (var (_, trackingNumber) in created)
        {
            await BackdateAsync(trackingNumber);
        }

        var poller1 = app1.Services.GetRequiredService<TrackingPoller>();
        var poller2 = app2.Services.GetRequiredService<TrackingPoller>();
        var tasks = new List<Task>
        {
            RunAutoDeliveryAsync(app1), RunAutoDeliveryAsync(app2), RunAutoDeliveryAsync(app1),
            RunPollerAsync(app1), RunPollerAsync(app2),
        };
        tasks.AddRange(created.Select(c => poller1.PollNowAsync(c.TrackingNumber, Ct)));
        tasks.AddRange(created.Select(c => poller2.PollNowAsync(c.TrackingNumber, Ct)));
        await Task.WhenAll(tasks);
        // Bir PollNow, auto UPDATE'ten önce firmayı CREATED görmüş olabilir: son bir tur durumu oturtur.
        await RunPollerAsync(app1);

        foreach (var (orderId, trackingNumber) in created)
        {
            Assert.Equal("DELIVERED", await CarrierStatusAsync(trackingNumber));
            Assert.Equal(ShipmentStatus.Delivered, (await GetAsync(app1, orderId)).Status);
            await AssertEventsConsistentAsync(app1, orderId);
            Assert.Equal(
                [CargoTopology.ShipmentCreated, CargoTopology.ShipmentDelivered],
                (await EventsAsync(containers, orderId)).Select(e => e.RoutingKey));
        }
    }

    [Fact]
    public async Task Otomatik_teslim_ile_test_ucundan_DELIVERY_FAILED_aynı_anda_gelince_olaylar_tutarlı_kalır()
    {
        await using var app = App();
        await DrainAsync(app);
        using var client = Client(app);
        var created = new List<(long OrderId, string TrackingNumber)>();
        for (var i = 0; i < 6; i++)
        {
            created.Add(await CreatedAsync(app));
        }
        foreach (var (_, trackingNumber) in created)
        {
            await BackdateAsync(trackingNumber);
        }

        var tasks = new List<Task> { RunAutoDeliveryAsync(app) };
        tasks.AddRange(created.Select(async c =>
        {
            var response = await client.PostAsJsonAsync(
                $"/test/fake-carrier/shipments/{c.TrackingNumber}/status", new { status = "DELIVERY_FAILED" }, Ct);
            Assert.Equal(HttpStatusCode.NoContent, response.StatusCode);
        }));
        tasks.Add(RunAutoDeliveryAsync(app));
        await Task.WhenAll(tasks);
        await RunPollerAsync(app);

        foreach (var (orderId, _) in created)
        {
            await AssertEventsConsistentAsync(app, orderId);
            var status = (await GetAsync(app, orderId)).Status;
            Assert.Contains(status, new[] { ShipmentStatus.Delivered, ShipmentStatus.DeliveryFailed });
        }
    }

    [Fact]
    public async Task Tur_PollNow_sırasında_iptal_edilirse_satırlar_DELIVERED_kalır_ikinci_olay_çıkmaz_periyodik_tur_telafi_eder()
    {
        // Firma sorgusu yavaş: tur, ilk PollNow beklerken iptal edilir (servis kapanışı benzetimi).
        await using var app = App(extra: new() { ["Carrier:Fake:DelayMs"] = "400" });
        await DrainAsync(app);
        var created = new List<(long OrderId, string TrackingNumber)>();
        for (var i = 0; i < 3; i++)
        {
            created.Add(await CreatedAsync(app));
        }
        foreach (var (_, trackingNumber) in created)
        {
            await BackdateAsync(trackingNumber);
        }

        using var cts = CancellationTokenSource.CreateLinkedTokenSource(Ct);
        cts.CancelAfter(TimeSpan.FromMilliseconds(150));
        await Assert.ThrowsAnyAsync<OperationCanceledException>(() => RunAutoDeliveryAsync(app, cts.Token));

        foreach (var (orderId, trackingNumber) in created)
        {
            Assert.Equal("DELIVERED", await CarrierStatusAsync(trackingNumber));
            Assert.Equal(ShipmentStatus.Created, (await GetAsync(app, orderId)).Status);
        }

        // Yeni tur aynı satırları yeniden çevirmez (firma satırı zaten DELIVERED).
        Assert.Equal(0, await RunAutoDeliveryAsync(app));

        // Periyodik takip turu telafi eder.
        await RunPollerAsync(app);
        foreach (var (orderId, _) in created)
        {
            Assert.Equal(ShipmentStatus.Delivered, (await GetAsync(app, orderId)).Status);
            Assert.Equal(
                [CargoTopology.ShipmentCreated, CargoTopology.ShipmentDelivered],
                (await EventsAsync(containers, orderId)).Select(e => e.RoutingKey));
            await AssertEventsConsistentAsync(app, orderId);
        }
    }

    [Fact]
    public async Task PollNow_firma_sorgusundan_sonra_düşerse_5_dakikalık_periyodik_tur_süre_dolunca_teslim_eder()
    {
        // PollNow satırı sahiplenip (last_polled_at = şimdi) firma sorgusunda başarısız olmuş gibi.
        await using var app = App(extra: new() { ["Workers:PollInterval"] = "00:05:00" });
        await DrainAsync(app);
        var (orderId, trackingNumber) = await CreatedAsync(app);
        await Db.ExecuteAsync(containers,
            "UPDATE cargo.fake_carrier_shipments SET status = 'DELIVERED', updated_at = now() WHERE tracking_number = $1",
            trackingNumber);
        await Db.ExecuteAsync(containers,
            "UPDATE cargo.shipments SET last_polled_at = now() WHERE tracking_number = $1", trackingNumber);

        await RunPollerAsync(app);
        Assert.Equal(ShipmentStatus.Created, (await GetAsync(app, orderId)).Status);

        // 5 dk geçmiş gibi.
        await Db.ExecuteAsync(containers,
            "UPDATE cargo.shipments SET last_polled_at = now() - interval '6 minutes' WHERE tracking_number = $1",
            trackingNumber);
        await RunPollerAsync(app);

        Assert.Equal(ShipmentStatus.Delivered, (await GetAsync(app, orderId)).Status);
        await AssertEventsConsistentAsync(app, orderId);
    }

    [Fact]
    public async Task Servis_yeniden_başlayınca_zamanı_gelmiş_gönderi_yeni_kopyada_teslim_edilir_ayar_kapalı_kopya_dokunmaz()
    {
        long orderId;
        string trackingNumber;
        await using (var first = App())
        {
            await DrainAsync(first);
            (orderId, trackingNumber) = await CreatedAsync(first);
        }
        await BackdateAsync(trackingNumber);

        await using (var disabled = App(autoDeliverAfter: null))
        {
            Assert.Null(disabled.Services.GetService<FakeAutoDelivery>());
            await RunPollerAsync(disabled);
            Assert.Equal(ShipmentStatus.Created, (await GetAsync(disabled, orderId)).Status);
            Assert.Equal("CREATED", await CarrierStatusAsync(trackingNumber));
        }

        await using var restarted = App();
        Assert.True(await RunAutoDeliveryAsync(restarted) >= 1);
        Assert.Equal(ShipmentStatus.Delivered, (await GetAsync(restarted, orderId)).Status);
        await AssertEventsConsistentAsync(restarted, orderId);
    }

    [Fact]
    public async Task Aynı_anahtarla_tekrar_açma_auto_deliver_at_değerini_ileri_atmaz()
    {
        await using var app = App();
        await DrainAsync(app);
        var (orderId, trackingNumber) = await CreatedAsync(app);
        await BackdateAsync(trackingNumber);
        var before = await Db.ScalarAsync<DateTime?>(containers,
            "SELECT auto_deliver_at FROM cargo.fake_carrier_shipments WHERE tracking_number = $1", trackingNumber);

        var again = await app.Services.GetRequiredService<FakeCarrierGateway>().CreateAsync(
            $"order-{orderId}", Recipient(), new() { ItemCount = 1, DeclaredValue = 10m }, Ct);

        Assert.Equal(trackingNumber, Assert.IsType<Carriers.CarrierCreateResult.Created>(again).TrackingNumber);
        Assert.Equal(before, await Db.ScalarAsync<DateTime?>(containers,
            "SELECT auto_deliver_at FROM cargo.fake_carrier_shipments WHERE tracking_number = $1", trackingNumber));
    }

    [Fact]
    public async Task DELIVERY_FAILED_sonrası_yeniden_yola_çıkan_gönderi_eski_süreyle_teslim_edilir_sıra_1_den_4_e()
    {
        await using var app = App();
        await DrainAsync(app);
        // Ortak veritabanında önceki testlerden süresi dolmuş gönderi kalabilir; sayım yalnız bu testin gönderisini ölçsün.
        await RunAutoDeliveryAsync(app);
        var (orderId, trackingNumber) = await CreatedAsync(app);
        var gateway = app.Services.GetRequiredService<FakeCarrierGateway>();
        var poller = app.Services.GetRequiredService<TrackingPoller>();
        await gateway.SetStatusAsync(trackingNumber, ShipmentStatus.DeliveryFailed, Ct);
        await poller.PollNowAsync(trackingNumber, Ct);
        await BackdateAsync(trackingNumber);
        Assert.Equal(0, await RunAutoDeliveryAsync(app));

        await gateway.SetStatusAsync(trackingNumber, ShipmentStatus.InTransit, Ct);
        await poller.PollNowAsync(trackingNumber, Ct);
        Assert.True(await RunAutoDeliveryAsync(app) >= 1);

        Assert.Equal(
            [CargoTopology.ShipmentCreated, CargoTopology.ShipmentDeliveryFailed, CargoTopology.ShipmentInTransit,
             CargoTopology.ShipmentDelivered],
            (await EventsAsync(containers, orderId)).Select(e => e.RoutingKey));
        await AssertEventsConsistentAsync(app, orderId);
    }

    [Fact]
    public async Task Arka_plan_döngüsü_Workers_açıkken_süre_dolunca_kendiliğinden_teslim_eder()
    {
        await using var app = App(autoDeliverAfter: "00:00:01", extra: new() { ["Workers:Enabled"] = "true" });
        _ = app.Services;
        var orderId = await RequestAsync(app);

        var deadline = DateTime.UtcNow.AddSeconds(30);
        Shipment shipment;
        do
        {
            await Task.Delay(500, Ct);
            shipment = await GetAsync(app, orderId);
        }
        while (shipment.Status != ShipmentStatus.Delivered && DateTime.UtcNow < deadline);

        Assert.Equal(ShipmentStatus.Delivered, shipment.Status);
        await AssertEventsConsistentAsync(app, orderId);
    }

    [Fact]
    public async Task Otomatik_teslim_logları_alıcı_bilgisi_içermez()
    {
        var logs = new LogCapture();
        await using var app = App(logs: logs);
        await DrainAsync(app);
        var (_, trackingNumber) = await CreatedAsync(app);
        await BackdateAsync(trackingNumber);
        await RunAutoDeliveryAsync(app);

        Assert.Contains(logs.Lines, line => line.Contains("GEÇİCİ otomatik teslim") && line.Contains(trackingNumber));
        foreach (var secret in new[] { FirstName, LastName, Phone, Address })
        {
            Assert.DoesNotContain(logs.Lines, line => line.Contains(secret));
        }
    }

    [Fact]
    public async Task auto_deliver_at_saat_dilimli_sütundur_ve_DB_oturum_saat_dilimi_karşılaştırmayı_bozmaz()
    {
        Assert.Equal("timestamp with time zone", await Db.ScalarAsync<string>(containers,
            "SELECT data_type FROM information_schema.columns WHERE table_schema = 'cargo' " +
            "AND table_name = 'fake_carrier_shipments' AND column_name = 'auto_deliver_at'"));
    }
}

/// <summary>QA: otomatik teslim ayarının açılış davranışı (veritabanı gerekmez).</summary>
public sealed class FakeAutoDeliveryConfigQaTests
{
    private static Dictionary<string, string?> Settings(params (string Key, string? Value)[] extra)
    {
        var settings = new Dictionary<string, string?>
        {
            ["ConnectionStrings:Cargo"] = "Host=127.0.0.1;Port=1;Database=eticaret;Username=cargo_app;Password=x;Timeout=3",
            ["Database:MigrateOnStartup"] = "false",
            ["Carrier:Provider"] = "Fake",
        };
        foreach (var (key, value) in extra)
        {
            settings[key] = value;
        }
        return settings;
    }

    /// <summary>
    /// Production'da otomatik teslim açık kalırsa gerçek müşterilerin siparişleri kargoya hiç verilmeden
    /// 20 sn sonra "teslim edildi" olur (shipment.delivered → backend). Test uçları Production'da
    /// engellendiği gibi bu GEÇİCİ ayar da engellenmeli.
    /// </summary>
    [Fact]
    public void Production_ortamında_otomatik_teslim_açıksa_uygulama_açılmaz()
    {
        using var app = new TestApp(Settings(
            ("environment", "Production"),
            ("Carrier:Fake:AutoDeliverAfter", "00:00:20")));

        var ex = Record.Exception(() => app.CreateClient());

        Assert.NotNull(ex);
        Assert.Contains("Carrier:Fake:AutoDeliverAfter", ex.ToString());
        Assert.Contains("Production", ex.ToString());
    }

    [Theory]
    [InlineData("20")]      // TimeSpan.Parse("20") = 20 gün: "20 sn" sanılıp yazılırsa reddedilmeli
    [InlineData("1.00:00:00.001")]
    public void Sınır_dışı_ya_da_yanlış_anlaşılan_süre_reddedilir(string value)
    {
        using var app = new TestApp(Settings(("Carrier:Fake:AutoDeliverAfter", value)));

        var ex = Record.Exception(() => app.CreateClient());

        Assert.NotNull(ex);
        Assert.Contains("Carrier:Fake:AutoDeliverAfter", ex.ToString());
    }

    [Fact]
    public void Biçimi_bozuk_süre_ayar_adını_söyleyerek_açılışı_durdurur()
    {
        using var app = new TestApp(Settings(("Carrier:Fake:AutoDeliverAfter", "yirmi saniye")));

        var ex = Record.Exception(() => app.CreateClient());

        Assert.NotNull(ex);
        Assert.Contains("Carrier:Fake:AutoDeliverAfter", ex.ToString());
    }

    [Fact]
    public void Sağlayıcı_Fake_değilse_ayar_verilse_de_iş_kaydedilmez()
    {
        var carrier = new CarrierSettings { Provider = "Yurtici", Fake = { AutoDeliverAfter = TimeSpan.FromSeconds(20) } };
        Assert.False(FakeAutoDelivery.IsEnabled(carrier));
    }
}
