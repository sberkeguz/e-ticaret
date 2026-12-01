using RabbitMQ.Client;

namespace CargoService.Messaging;

/// <summary>
/// Kargo mesajlaşma sözleşmesi (v1): exchange, kuyruk ve routing key adları.
///
/// Topoloji sahibi: <c>docker/rabbitmq/init-cargo-user.sh</c>. Exchange, kuyruk ve bağları yalnız bu
/// yönetici betiği tanımlar; bu servis hiçbir şey tanımlamaz, yalnız <see cref="VerifyAsync"/> ile var
/// olduklarını doğrular. Aşağıdaki argümanlar betikteki ve canlı RabbitMQ'daki değerlerle birebir aynıdır;
/// değiştirilmez (farklı argümanla yeniden tanım PRECONDITION_FAILED ile reddedilir).
///
/// Sürüm kuralı: alanlar silinmez ve anlamı değişmez, yalnızca yeni alan eklenir. Kırıcı değişiklik
/// gerekirse yeni bir mesaj tipi açılır.
/// </summary>
public static class CargoTopology
{
    /// <summary>Topic, durable; yönlendirilemeyen mesajlar <see cref="UnroutedExchange"/>'e gider.</summary>
    public const string Exchange = "cargo";

    /// <summary>Fanout, durable. Hiçbir kuyruğa yönlenemeyen mesaj kaybolmasın diye buraya düşer.</summary>
    public const string UnroutedExchange = "cargo.unrouted";

    /// <summary>Durable; <see cref="UnroutedExchange"/>'e bağlıdır.</summary>
    public const string UnroutedQueue = "cargo.unrouted";

    /// <summary>Backend'in "kargoya ver" komutu. Olay anahtarlarından ("shipment.*") ayrıdır.</summary>
    public const string ShipmentCreateRoutingKey = "commands.shipment.create";

    /// <summary>
    /// Komut kuyruğu. Durable; argümanlar <see cref="ShipmentRequestsQueueArguments"/>. Kurulum betiği
    /// tanımlar; servis kapalıyken komut kuyrukta bekler.
    /// </summary>
    public const string ShipmentRequestsQueue = "cargo.shipment-requests";

    /// <summary>Reddedilen (bozuk) komutların düştüğü kuyruk; durable, argümansız. Kurulum betiği tanımlar.</summary>
    public const string ShipmentRequestsDeadLetterQueue = ShipmentRequestsQueue + ".dlq";

    /// <summary>
    /// Direct, durable. <see cref="ShipmentRequestsQueue"/>'nun dead-letter exchange'i; yalnız
    /// <see cref="ShipmentRequestsDeadLetterQueue"/> bağlıdır (anahtar = DLQ adı). Varsayılan exchange ("")
    /// kullanılmaz: cargo kullanıcısının "" üzerinde yazma izni olsaydı her kuyruğa mesaj bırakabilirdi.
    /// </summary>
    public const string DeadLetterExchange = "cargo.dlx";

    /// <summary>
    /// Direct, durable. Tanınmayan hatada sayaçlı kopyanın komut kuyruğuna geri yayınlandığı exchange; yalnız
    /// <see cref="ShipmentRequestsQueue"/> bağlıdır (anahtar = kuyruk adı).
    /// </summary>
    public const string RetryExchange = "cargo.retry";

    /// <summary>Her olayda AMQP başlığı <c>x-event-version</c> olarak gider.</summary>
    public const int EventVersion = 1;

    public const string EventVersionHeader = "x-event-version";

    public const string ShipmentCreated = "shipment.created";
    public const string ShipmentInTransit = "shipment.in_transit";
    public const string ShipmentDelivered = "shipment.delivered";
    public const string ShipmentDeliveryFailed = "shipment.delivery_failed";
    public const string ShipmentFailed = "shipment.failed";

    /// <summary>
    /// <see cref="ShipmentRequestsQueue"/> argümanları — kurulum betiğiyle birebir aynı olmalıdır:
    /// <c>x-dead-letter-exchange = "cargo.dlx"</c> (<see cref="DeadLetterExchange"/>) ve
    /// <c>x-dead-letter-routing-key = "cargo.shipment-requests.dlq"</c>. Reddedilen mesaj böylece
    /// DLX'teki tek bağ üzerinden DLQ kuyruğuna gider.
    /// </summary>
    public static IDictionary<string, object?> ShipmentRequestsQueueArguments => new Dictionary<string, object?>
    {
        ["x-dead-letter-exchange"] = DeadLetterExchange,
        ["x-dead-letter-routing-key"] = ShipmentRequestsDeadLetterQueue,
    };

    /// <summary>
    /// Servisin doğrudan kullandığı adların var olduğunu pasif tanımla (passive declare) doğrular: yayın
    /// yaptığı <see cref="Exchange"/> ve <see cref="RetryExchange"/>, tükettiği <see cref="ShipmentRequestsQueue"/>.
    /// Hiçbir şey oluşturmaz ya da değiştirmez. Eksik bir ad varsa RabbitMQ 404 NOT_FOUND ile kanalı kapatır ve
    /// bu metot istisna fırlatır; çağıran (tüketici ve outbox relay) bekleyip yeniden dener, mesaj ve satır
    /// kaybolmaz.
    ///
    /// Diğer adlar (cargo.unrouted, cargo.dlx, DLQ) burada denetlenemez: RabbitMQ 4 pasif tanıma da izin
    /// arar ve cargo kullanıcısının bu adlarda hiçbir izni olmadığından 403 ACCESS_REFUSED döner. Pasif tanım
    /// argümanları ve bağları da denetlemez; bunların doğruluğu kurulum betiğinin sorumluluğudur.
    /// </summary>
    public static async Task VerifyAsync(IChannel channel, CancellationToken ct = default)
    {
        await channel.ExchangeDeclarePassiveAsync(Exchange, ct);
        await channel.ExchangeDeclarePassiveAsync(RetryExchange, ct);
        await channel.QueueDeclarePassiveAsync(ShipmentRequestsQueue, ct);
    }
}
