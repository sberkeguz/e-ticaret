using System.Collections.Concurrent;
using System.Text;
using System.Net.Http.Json;
using CargoService.Carriers.Fake;
using CargoService.Data;
using CargoService.Shipping;
using CargoService.Tests.Infrastructure;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Hosting;
using Microsoft.AspNetCore.Http;
using Microsoft.EntityFrameworkCore;
using Microsoft.Extensions.DependencyInjection;
using Npgsql;
using OpenTelemetry;
using OpenTelemetry.Logs;
using OpenTelemetry.Metrics;
using OpenTelemetry.Trace;
using static CargoService.Tests.Infrastructure.Shipments;

namespace CargoService.Tests;

/// <summary>
/// OpenTelemetry/OTLP dışa aktarımı: OTEL_EXPORTER_OTLP_ENDPOINT boşken hiç kurulmaz; doluyken izler,
/// ölçümler ve loglar o adrese (http/protobuf) gider. Gönderilen gövdede SQL metni, alıcı bilgisi ve
/// iç token bulunmaz.
/// </summary>
[Collection("Integration")]
public sealed class TelemetryTests(ContainersFixture containers)
{
    [Fact]
    public async Task Uç_noktası_boşken_dışa_aktarım_kurulmaz()
    {
        await using var app = TestApp.For(containers, FastSettings(new()
        {
            ["OTEL_EXPORTER_OTLP_ENDPOINT"] = "",
        }));

        Assert.Null(app.Services.GetService<TracerProvider>());
        Assert.Null(app.Services.GetService<MeterProvider>());
        Assert.Null(app.Services.GetService<LoggerProvider>());
    }

    [Fact]
    public async Task Uç_noktası_doluyken_izler_ölçümler_ve_loglar_gider_SQL_ve_kişisel_veri_gitmez()
    {
        await using var collector = await FakeCollector.StartAsync();
        await using var app = TestApp.For(containers, FastSettings(new()
        {
            ["OTEL_EXPORTER_OTLP_ENDPOINT"] = collector.Endpoint,
            ["OTEL_EXPORTER_OTLP_PROTOCOL"] = "http/protobuf",
        }));

        var tracer = app.Services.GetService<TracerProvider>();
        var meter = app.Services.GetService<MeterProvider>();
        var logger = app.Services.GetService<LoggerProvider>();
        Assert.NotNull(tracer);
        Assert.NotNull(meter);
        Assert.NotNull(logger);

        // Alıcı bilgisi SQL parametresi olarak veritabanına yazılır, firmaya gönderilir; gösterge bir tur hesaplanır.
        await RequestAsync(app);
        await RunWorkerAsync(app);
        await RunReconcilerAsync(app);
        using (var client = Client(app))
        {
            (await client.GetAsync("/health/ready", Ct)).EnsureSuccessStatusCode();
            (await client.GetAsync("/health/live", Ct)).EnsureSuccessStatusCode();
            // Sağlık uçları dışındaki bir istek izlenir (hata planını temizler; zararsız).
            (await client.PostAsJsonAsync($"{FakeCarrierEndpoints.Prefix}/faults", new { mode = "None" }, Ct))
                .EnsureSuccessStatusCode();
        }
        // Postgres hata metni değer taşıyabilir (ör. invalid input syntax ... "değer"); hatalı sorgunun izi gitmez.
        await using (var scope = app.Services.CreateAsyncScope())
        {
            var db = scope.ServiceProvider.GetRequiredService<CargoDbContext>();
            await Assert.ThrowsAsync<PostgresException>(() =>
                db.Database.ExecuteSqlRawAsync($"DO $$ BEGIN RAISE EXCEPTION '{FirstName}'; END $$", Ct));
        }

        Assert.True(tracer.ForceFlush(10_000));
        Assert.True(meter.ForceFlush(10_000));
        Assert.True(logger.ForceFlush(10_000));

        var traces = collector.Body("/v1/traces");
        var metrics = collector.Body("/v1/metrics");
        var logs = collector.Body("/v1/logs");

        // Servis adı varsayılanı, Npgsql izleri ve ASP.NET Core istek izi.
        Assert.Contains("cargo-service", traces);
        Assert.Contains("postgresql", traces);
        Assert.Contains($"{FakeCarrierEndpoints.Prefix}/faults", traces);
        // Sağlık yoklamaları (Docker her 5 sn'de bir) iz üretmez.
        Assert.DoesNotContain("/health", traces);
        // Özel ölçüm adı değişmeden gider.
        Assert.Contains(ShipmentReconciler.MeterName, metrics);
        Assert.Contains(ShipmentReconciler.UncertainMetric, metrics);
        Assert.NotEmpty(logs);
        // Npgsql havuz ölçümleri gidiyor: havuz adı bağlantı dizesinden (şifresiz) türer, kullanıcı adı görünür.
        Assert.Contains("db.client.connection.pool.name", metrics);
        Assert.Contains("cargo_app", metrics);

        // SQL metni ve parametreler hiçbir sinyale konmaz; uygulamanın DB ve RabbitMQ şifreleri de gitmez.
        var dbPassword = new NpgsqlConnectionStringBuilder(containers.CargoConnectionString).Password;
        var rabbitPassword = Uri.UnescapeDataString(new Uri(containers.CargoRabbitMqUrl).UserInfo.Split(':')[1]);
        Assert.False(string.IsNullOrEmpty(dbPassword));
        Assert.False(string.IsNullOrEmpty(rabbitPassword));
        foreach (var body in new[] { traces, metrics, logs })
        {
            Assert.DoesNotContain("db.query.text", body);
            Assert.DoesNotContain("db.statement", body);
            Assert.DoesNotContain("INSERT INTO", body, StringComparison.OrdinalIgnoreCase);
            Assert.DoesNotContain("SELECT ", body, StringComparison.OrdinalIgnoreCase);
            Assert.DoesNotContain(dbPassword, body);
            Assert.DoesNotContain(rabbitPassword, body);
            Assert.DoesNotContain(FirstName, body);
            Assert.DoesNotContain(LastName, body);
            Assert.DoesNotContain(Phone, body);
            Assert.DoesNotContain(Address, body);
            Assert.DoesNotContain(Token, body);
        }
    }

    /// <summary>OTLP/HTTP isteklerini kabul edip gövdelerini yola göre saklayan yerel alıcı.</summary>
    private sealed class FakeCollector : IAsyncDisposable
    {
        private readonly WebApplication _app;
        private readonly ConcurrentQueue<(string Path, byte[] Body)> _requests = new();

        private FakeCollector(WebApplication app) => _app = app;

        public string Endpoint => _app.Urls.Single();

        public static async Task<FakeCollector> StartAsync()
        {
            var builder = WebApplication.CreateSlimBuilder();
            builder.WebHost.UseUrls("http://127.0.0.1:0");
            var app = builder.Build();
            var collector = new FakeCollector(app);
            app.MapPost("/v1/{signal}", async (HttpContext context) =>
            {
                using var buffer = new MemoryStream();
                await context.Request.Body.CopyToAsync(buffer);
                collector._requests.Enqueue((context.Request.Path.Value!, buffer.ToArray()));
                return Results.Ok();
            });
            await app.StartAsync(Ct);
            return collector;
        }

        /// <summary>Bu yola gelen bütün gövdeler (protobuf içindeki metinler UTF-8 olarak aranabilir).</summary>
        public string Body(string path) => string.Concat(_requests
            .Where(request => request.Path == path)
            .Select(request => Encoding.UTF8.GetString(request.Body)));

        public async ValueTask DisposeAsync() => await _app.DisposeAsync();
    }
}
