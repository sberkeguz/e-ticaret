using System.Text.Json;
using CargoService.Messaging;
using CargoService.Messaging.Contracts;
using CargoService.Tests.Infrastructure;
using Microsoft.Extensions.DependencyInjection;
using RabbitMQ.Client;

namespace CargoService.Tests;

/// <summary>
/// Topoloji eksikken (kurulum betiği çalışmamış ya da bir ad silinmiş) servis hiçbir şey tanımlamaz; tüketici
/// ve outbox relay bekleyip yeniden dener, komut ve olay kaybolmaz. Eksik ad olarak cargo.retry kullanılır:
/// silinmesi kuyruktaki mesajlara ve "cargo" üzerindeki konu izinlerine dokunmaz, yönetici geri kurar.
/// </summary>
[Collection("Integration")]
public sealed class MissingTopologyTests(ContainersFixture containers)
{
    [Fact]
    public async Task Topoloji_eksikken_outbox_satırı_bekler_kurulunca_gider()
    {
        await using var app = TestApp.For(containers);
        _ = app.Services; // uygulamayı açar (migration)
        await using var rabbit = await RabbitTestClient.ConnectAsync(containers);
        // Başka testlerden bir partiden (20) fazla satır kalmış olabilir; o zaman bu testin satırı ilk partiye girmez.
        for (var i = 0; i < 25; i++)
        {
            await Db.InsertOutboxAsync(containers, "shipment.test.artik");
        }
        await using (var drain = TestApp.For(containers)) // ayrı örnek: bu testin relay'i kanalını topoloji eksikken açmalı
        {
            await Relay(drain).RunOnceAsync(Ct);
        }
        Assert.Equal(0L, await Db.ScalarAsync<long>(containers,
            "SELECT count(*) FROM cargo.outbox_messages WHERE published_at IS NULL"));
        var routingKey = $"shipment.test.eksik.{Guid.NewGuid():N}";
        var queue = await rabbit.BindTemporaryQueueAsync(routingKey);
        var id = await Db.InsertOutboxAsync(containers, routingKey);

        await using (await RetryExchangeMissingAsync())
        {
            Assert.Equal(0, await Relay(app).RunOnceAsync(Ct));

            Assert.Null(await Db.ScalarAsync<DateTime?>(containers,
                "SELECT published_at FROM cargo.outbox_messages WHERE id = $1", id));
            Assert.Contains("OperationInterruptedException", await Db.ScalarAsync<string>(containers,
                "SELECT last_error FROM cargo.outbox_messages WHERE id = $1", id));
        }

        await Relay(app).RunOnceAsync(Ct);

        Assert.NotNull(await rabbit.FindAsync(queue, id.ToString()));
        Assert.NotNull(await Db.ScalarAsync<DateTime?>(containers,
            "SELECT published_at FROM cargo.outbox_messages WHERE id = $1", id));
    }

    [Fact]
    public async Task Topoloji_eksikken_tüketici_çökmez_komut_kuyrukta_bekler_kurulunca_işlenir()
    {
        await using var app = TestApp.For(containers);
        await using var rabbit = await RabbitTestClient.ConnectAsync(containers);
        await rabbit.DrainAsync(CargoTopology.ShipmentRequestsQueue);
        var orderId = Random.Shared.NextInt64(1_000_000, long.MaxValue / 2);
        var command = Command(orderId);

        using var cts = CancellationTokenSource.CreateLinkedTokenSource(Ct);
        Task consuming;
        await using (var missing = await RetryExchangeMissingAsync())
        {
            await rabbit.PublishCommandAsync(JsonSerializer.Serialize(command, JsonSerializerOptions.Web), command.MessageId!);
            consuming = app.Services.GetRequiredService<ShipmentRequestsConsumer>().ConsumeAsync(cts.Token);

            await Task.Delay(TimeSpan.FromSeconds(2), Ct);

            Assert.False(consuming.IsCompleted); // döngü sürüyor: çökmedi, yeniden deneyecek
            Assert.Equal(0, await ShipmentCount(orderId));
            Assert.Equal(1u, await missing.MessageCountAsync(CargoTopology.ShipmentRequestsQueue));
        }

        try
        {
            // Tüketici ReconnectDelay (5 sn) sonra yeniden doğrular, bu kez geçer ve komutu işler.
            for (var i = 0; i < 200 && await ShipmentCount(orderId) == 0; i++)
            {
                await Task.Delay(100, Ct);
            }
        }
        finally
        {
            await cts.CancelAsync();
            await consuming;
        }

        Assert.Equal(1, await ShipmentCount(orderId));
    }

    /// <summary>
    /// Yönetici olarak cargo.retry'ı siler; dönen nesne dispose edilince init-cargo-user.sh'deki gibi geri kurar
    /// (direct, durable; komut kuyruğuna kuyruk adıyla bağlı).
    /// </summary>
    private async Task<MissingRetryExchange> RetryExchangeMissingAsync()
    {
        var connection = await new ConnectionFactory { Uri = new Uri(containers.RabbitMqUrl) }.CreateConnectionAsync(Ct);
        var channel = await connection.CreateChannelAsync(cancellationToken: Ct);
        await channel.ExchangeDeleteAsync(CargoTopology.RetryExchange, cancellationToken: Ct);
        return new MissingRetryExchange(connection, channel);
    }

    private sealed class MissingRetryExchange(IConnection connection, IChannel channel) : IAsyncDisposable
    {
        public async Task<uint> MessageCountAsync(string queue) =>
            (await channel.QueueDeclarePassiveAsync(queue)).MessageCount;

        public async ValueTask DisposeAsync()
        {
            await channel.ExchangeDeclareAsync(CargoTopology.RetryExchange, ExchangeType.Direct, durable: true, autoDelete: false);
            await channel.QueueBindAsync(CargoTopology.ShipmentRequestsQueue, CargoTopology.RetryExchange,
                CargoTopology.ShipmentRequestsQueue);
            await channel.DisposeAsync();
            await connection.DisposeAsync();
        }
    }

    private static ShipmentRequested Command(long orderId) => new()
    {
        MessageId = Guid.NewGuid().ToString(),
        Type = "ShipmentRequested",
        Version = 1,
        OccurredAt = DateTimeOffset.UtcNow,
        OrderId = orderId,
        RequestNo = 1,
        IdempotencyKey = $"order-{orderId}",
        PaymentStatus = "PAID",
        Recipient = new Recipient
        {
            FirstName = "Eksik",
            LastName = "Topoloji",
            Phone = "05550000000",
            City = "İstanbul",
            District = "Kadıköy",
            Neighborhood = "Moda",
            Address = "Test sokak 1",
        },
        Parcel = new Parcel { ItemCount = 1, DeclaredValue = 10m },
    };

    private Task<long> ShipmentCount(long orderId) =>
        Db.ScalarAsync<long>(containers, "SELECT count(*) FROM cargo.shipments WHERE order_id = $1", orderId);

    private static OutboxRelay Relay(TestApp app) => app.Services.GetRequiredService<OutboxRelay>();

    private static CancellationToken Ct => TestContext.Current.CancellationToken;
}
