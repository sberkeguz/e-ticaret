using System.Text;
using CargoService.Messaging;
using CargoService.Tests.Infrastructure;
using RabbitMQ.Client;
using RabbitMQ.Client.Events;
using RabbitMQ.Client.Exceptions;

namespace CargoService.Tests;

/// <summary>
/// cargo kullanıcısının RabbitMQ izinleri (docker/rabbitmq/init-cargo-user.sh, fixture'da gerçek betik
/// çalışır) ile topolojinin uyumu. Topolojiyi betik kurar; servis yalnız pasif olarak doğrular. cargo
/// kullanıcısı hiçbir exchange/kuyruk tanımlayamaz, silemez, bağlayamaz; "cargo.unrouted"u okuyamaz ve
/// varsayılan exchange ("") üzerinden başka servislerin kuyruklarına (ör. iyzico.charge-requests) mesaj
/// bırakamaz. Yapabildikleri: "cargo"ya shipment.* yayını, komut kuyruğunu tüketmek ve cargo.retry'a yeniden yayın.
/// </summary>
[Collection("Integration")]
public sealed class RabbitPermissionsTests(ContainersFixture containers)
{
    private const ushort AccessRefused = 403;

    public static TheoryData<string> Exchanges =>
        [CargoTopology.Exchange, CargoTopology.UnroutedExchange, CargoTopology.DeadLetterExchange, CargoTopology.RetryExchange];

    public static TheoryData<string> Queues =>
        [CargoTopology.UnroutedQueue, CargoTopology.ShipmentRequestsQueue, CargoTopology.ShipmentRequestsDeadLetterQueue];

    [Fact]
    public async Task Cargo_kullanıcısı_topolojiyi_doğrulayabilir()
    {
        await using var connection = await ConnectAsCargoAsync();
        await using var channel = await connection.CreateChannelAsync(cancellationToken: Ct);

        await CargoTopology.VerifyAsync(channel, Ct);

        Assert.True(channel.IsOpen);
    }

    [Theory]
    [MemberData(nameof(Exchanges))]
    public async Task Cargo_kullanıcısı_exchange_silemez(string exchange) =>
        await AssertRefusedAsync(channel => channel.ExchangeDeleteAsync(exchange, cancellationToken: Ct));

    [Theory]
    [MemberData(nameof(Queues))]
    public async Task Cargo_kullanıcısı_kuyruk_silemez(string queue) =>
        await AssertRefusedAsync(channel => channel.QueueDeleteAsync(queue, cancellationToken: Ct));

    /// <summary>Var olanla birebir aynı ayarlarla bile aktif tanım reddedilir (configure izni yok).</summary>
    [Theory]
    [MemberData(nameof(Exchanges))]
    [InlineData("cargo.kendi-exchangei")]
    public async Task Cargo_kullanıcısı_exchange_tanımlayamaz(string exchange)
    {
        var (type, arguments) = exchange switch
        {
            CargoTopology.Exchange => (ExchangeType.Topic,
                new Dictionary<string, object?> { ["alternate-exchange"] = CargoTopology.UnroutedExchange }),
            CargoTopology.UnroutedExchange => (ExchangeType.Fanout, null),
            _ => (ExchangeType.Direct, (Dictionary<string, object?>?)null),
        };
        await AssertRefusedAsync(channel => channel.ExchangeDeclareAsync(exchange, type, durable: true,
            autoDelete: false, arguments: arguments, cancellationToken: Ct));
    }

    [Theory]
    [MemberData(nameof(Queues))]
    [InlineData("cargo.kendi-kuyrugu")]
    [InlineData("")] // sunucu adlı (amq.gen-*) geçici kuyruk da tanımlanamaz
    public async Task Cargo_kullanıcısı_kuyruk_tanımlayamaz(string queue)
    {
        var arguments = queue == CargoTopology.ShipmentRequestsQueue ? CargoTopology.ShipmentRequestsQueueArguments : null;
        var temporary = queue == "";
        await AssertRefusedAsync(channel => channel.QueueDeclareAsync(queue, durable: !temporary, exclusive: temporary,
            autoDelete: temporary, arguments: arguments, cancellationToken: Ct));
    }

    /// <summary>
    /// Bağ kuramaz ve var olan bağı sökemez: ne bir kuyruğu komutlara bağlayabilir, ne exchange'den
    /// exchange'e bağ kurabilir, ne de komut kuyruğunun bağını kaldırıp komutları cargo.unrouted'a düşürebilir.
    /// </summary>
    [Theory]
    [InlineData("kuyruk-bagi-unrouted")]
    [InlineData("kuyruk-bagi-komut-kuyrugu")]
    [InlineData("exchange-bagi")]
    [InlineData("bag-sokme")]
    public async Task Cargo_kullanıcısı_bağ_kuramaz_ve_sökemez(string kind) =>
        await AssertRefusedAsync(channel => kind switch
        {
            "kuyruk-bagi-unrouted" => channel.QueueBindAsync(CargoTopology.UnroutedQueue, CargoTopology.Exchange,
                "commands.#", cancellationToken: Ct),
            "kuyruk-bagi-komut-kuyrugu" => channel.QueueBindAsync(CargoTopology.ShipmentRequestsQueue,
                CargoTopology.Exchange, "#", cancellationToken: Ct),
            "exchange-bagi" => channel.ExchangeBindAsync(CargoTopology.RetryExchange, CargoTopology.Exchange,
                "commands.#", cancellationToken: Ct),
            _ => channel.QueueUnbindAsync(CargoTopology.ShipmentRequestsQueue, CargoTopology.Exchange,
                CargoTopology.ShipmentCreateRoutingKey, cancellationToken: Ct),
        });

    [Theory]
    [InlineData("get")]
    [InlineData("consume")]
    [InlineData("purge")]
    public async Task Cargo_kullanıcısı_cargo_unroutedı_okuyamaz(string kind) =>
        await AssertRefusedAsync(channel => kind switch
        {
            "get" => channel.BasicGetAsync(CargoTopology.UnroutedQueue, autoAck: false, Ct),
            "consume" => channel.BasicConsumeAsync(CargoTopology.UnroutedQueue, autoAck: false,
                new AsyncEventingBasicConsumer(channel), Ct),
            _ => channel.QueuePurgeAsync(CargoTopology.UnroutedQueue, Ct),
        });

    [Fact]
    public async Task Cargo_kullanıcısı_shipment_olayı_yayınlayabilir()
    {
        await using var admin = await RabbitTestClient.ConnectAsync(containers);
        var routingKey = $"shipment.test.izin.{Guid.NewGuid():N}";
        var queue = await admin.BindTemporaryQueueAsync(routingKey);
        await using var connection = await ConnectAsCargoAsync();
        await using var channel = await ConfirmChannelAsync(connection);
        var messageId = Guid.NewGuid().ToString();

        await channel.BasicPublishAsync(CargoTopology.Exchange, routingKey, mandatory: true,
            new BasicProperties { MessageId = messageId }, Encoding.UTF8.GetBytes("{}"), Ct);

        Assert.NotNull(await admin.FindAsync(queue, messageId));
    }

    [Theory]
    [InlineData("iyzico.charge-requests")]
    [InlineData(CargoTopology.ShipmentRequestsQueue)]
    public async Task Cargo_kullanıcısı_varsayılan_exchangee_yayınlayamaz(string queue)
    {
        await using var admin = await RabbitTestClient.ConnectAsync(containers);
        await using var connection = await ConnectAsCargoAsync();
        await using var channel = await ConfirmChannelAsync(connection);

        await Assert.ThrowsAnyAsync<Exception>(async () =>
            await channel.BasicPublishAsync("", queue, mandatory: false, new BasicProperties(),
                Encoding.UTF8.GetBytes("{}"), Ct));

        Assert.Equal(AccessRefused, channel.CloseReason?.ReplyCode);
    }

    [Fact]
    public async Task Cargo_kullanıcısı_komut_yayınlayamaz()
    {
        await using var admin = await RabbitTestClient.ConnectAsync(containers);
        await using var connection = await ConnectAsCargoAsync();
        await using var channel = await ConfirmChannelAsync(connection);

        await Assert.ThrowsAnyAsync<Exception>(async () =>
            await channel.BasicPublishAsync(CargoTopology.Exchange, CargoTopology.ShipmentCreateRoutingKey,
                mandatory: false, new BasicProperties(), Encoding.UTF8.GetBytes("{}"), Ct));

        Assert.Equal(AccessRefused, channel.CloseReason?.ReplyCode);
    }

    /// <summary>
    /// Yeniden yayın yolu: cargo kullanıcısı retry exchange'ine yayınlar, kopya komut kuyruğuna düşer;
    /// reddedilen komut adlı DLX üzerinden DLQ'ya gider.
    /// </summary>
    [Fact]
    public async Task Retry_exchangei_komut_kuyruğuna_reddedilen_komut_adlı_DLX_ile_DLQya_gider()
    {
        await using var admin = await RabbitTestClient.ConnectAsync(containers);
        await admin.DrainAsync(CargoTopology.ShipmentRequestsQueue);
        await using var connection = await ConnectAsCargoAsync();
        await using var channel = await ConfirmChannelAsync(connection);
        var messageId = Guid.NewGuid().ToString();

        await channel.BasicPublishAsync(CargoTopology.RetryExchange, CargoTopology.ShipmentRequestsQueue, mandatory: true,
            new BasicProperties { MessageId = messageId, Persistent = true }, Encoding.UTF8.GetBytes("{}"), Ct);

        BasicGetResult? got = null;
        for (var i = 0; i < 50 && got is null; i++)
        {
            got = await channel.BasicGetAsync(CargoTopology.ShipmentRequestsQueue, autoAck: false, Ct);
            if (got is null)
            {
                await Task.Delay(100, Ct);
            }
        }
        Assert.NotNull(got);
        Assert.Equal(messageId, got.BasicProperties.MessageId);
        await channel.BasicRejectAsync(got.DeliveryTag, requeue: false, Ct);

        var dead = await admin.FindAsync(CargoTopology.ShipmentRequestsDeadLetterQueue, messageId);
        Assert.NotNull(dead);
        // x-first-death-exchange asıl yayının exchange'idir (cargo.retry), DLX değil; DLX'in cargo.dlx olduğu
        // kuyruk argümanlarından gelir (backend ile aynı argümanlar, CargoTopologyIntegrationTest).
        var headers = dead.BasicProperties.Headers!;
        Assert.Equal(CargoTopology.ShipmentRequestsQueue, Encoding.UTF8.GetString((byte[])headers["x-first-death-queue"]!));
        Assert.Equal("rejected", Encoding.UTF8.GetString((byte[])headers["x-first-death-reason"]!));
    }

    /// <summary>
    /// Tüketicinin "kopya kaybolmaz" güvencesinin dayanağı: retry exchange'inde yönlenemeyen mandatory yayın,
    /// onay izlemeli kanalda istisna verir (tüketici bu durumda aslını nack(requeue) eder, ack etmez).
    /// </summary>
    [Fact]
    public async Task Retry_exchangeinde_yönlenemeyen_mandatory_yayın_istisna_verir()
    {
        await using var admin = await RabbitTestClient.ConnectAsync(containers);
        await using var connection = await ConnectAsCargoAsync();
        await using var channel = await ConfirmChannelAsync(connection);

        await Assert.ThrowsAsync<PublishReturnException>(async () =>
            await channel.BasicPublishAsync(CargoTopology.RetryExchange, "bagi-olmayan-anahtar", mandatory: true,
                new BasicProperties(), Encoding.UTF8.GetBytes("{}"), Ct));
    }

    /// <summary>İşlemi cargo kullanıcısıyla yeni bir kanalda dener; RabbitMQ'nun 403 ile kanalı kapattığını doğrular.</summary>
    private async Task AssertRefusedAsync(Func<IChannel, Task> action)
    {
        await using var connection = await ConnectAsCargoAsync();
        await using var channel = await connection.CreateChannelAsync(cancellationToken: Ct);

        await Assert.ThrowsAnyAsync<OperationInterruptedException>(() => action(channel));

        Assert.Equal(AccessRefused, channel.CloseReason?.ReplyCode);
    }

    private async Task<IConnection> ConnectAsCargoAsync() =>
        await new ConnectionFactory { Uri = new Uri(containers.CargoRabbitMqUrl) }.CreateConnectionAsync(Ct);

    private static async Task<IChannel> ConfirmChannelAsync(IConnection connection) =>
        await connection.CreateChannelAsync(
            new CreateChannelOptions(publisherConfirmationsEnabled: true, publisherConfirmationTrackingEnabled: true), Ct);

    private static CancellationToken Ct => TestContext.Current.CancellationToken;
}
