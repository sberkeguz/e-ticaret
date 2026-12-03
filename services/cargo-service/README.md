# cargo-service

Kargo servisi (.NET 10, ASP.NET Core Minimal API, EF Core 10 + Npgsql, RabbitMQ.Client 7). Şu anki
kapsam: şema, sağlık uçları, outbox yayıncısı (K2), "kargoya ver" komut tüketicisi ve kayıt (K3),
kargo firması arayüzü + sahte firma ve test uçları (K4), gönderiyi firmada açan, takılı kayıtları
uzlaştıran, durumu sorgulayan ve eski veriyi temizleyen arka plan işleri (K5).

## Derleme ve test

Gerekenler: .NET SDK 10.0.401+ (`global.json`), testler için çalışan Docker (Testcontainers).

```sh
cd services/cargo-service
dotnet restore            # CI: dotnet restore --locked-mode
dotnet build -c Release
dotnet test -c Release    # Postgres 17 + RabbitMQ 4 kapsayıcıları oturum başına bir kez açılır
docker build -t cargo-service .
```

- Paket sürümleri `Directory.Packages.props` içinde merkezi tutulur; `packages.lock.json` dosyaları
  commit edilir. Sürüm değiştirince `dotnet restore` kilit dosyalarını günceller.
- Testler Microsoft.Testing.Platform ile çalışır (`global.json` → `test.runner`). Filtre xunit v3
  seçenekleriyle `--` sonrasına yazılır: `dotnet test -c Release -- --filter-class "CargoService.Tests.OutboxRelayTests"`
  (ayrıca `--filter-method "*ad*"`).
- Yeni migration: `dotnet tool restore && dotnet ef migrations add <Ad> --project src/CargoService --output-dir Data/Migrations`
  (veritabanı bağlantısı gerekmez).

## Yapılandırma

| Anahtar (ortam değişkeni) | Açıklama |
|---|---|
| `ConnectionStrings__Cargo` | **Zorunlu.** `cargo_app` rolüyle Npgsql bağlantı dizesi. Yoksa servis açılmaz. |
| `Database__MigrateOnStartup` | Varsayılan `true`: açılışta bekleyen migration'lar uygulanır. |
| `RabbitMq__Url` | amqp(s):// adresi. Boşsa olaylar outbox'ta bekler, komutlar dinlenmez; servis yine açılır. Loglanmaz. |
| `Workers__Enabled` | Varsayılan `true`: bütün arka plan işleri (yayıncı, tüketici, gönderi işleri, temizlik) çalışır (testlerde `false`). |
| `Workers__OutboxInterval` | Varsayılan `00:00:01`: yayıncının yedek tur aralığı (commit sonrası sinyal yanında). |
| `Workers__SendInterval` | Varsayılan `00:00:30`: gönderi açma işinin yedek tur aralığı (yeni REQUESTED gönderi commit edilince iş zaten hemen uyanır). |
| `Workers__ReconcileInterval` | Varsayılan `00:01:00`: uzlaştırıcının tur aralığı. |
| `Workers__SendingStuckAfter` | Varsayılan `00:02:00`: bu süreden uzun SENDING kalan kayıt firmada aranır. |
| `Workers__RetryBaseDelay` | Varsayılan `00:00:30`: belirsiz sonuçtan sonraki bekleme; her denemede iki katı, en fazla 1 saat. |
| `Workers__PollInterval` | Varsayılan `00:05:00`: firmadan takip durumu sorgulama aralığı. |
| `Workers__CleanupInterval` | Varsayılan `1.00:00:00`: temizlik işinin aralığı. |
| `Workers__UndeliveredRecipientRetention` | Varsayılan `90.00:00:00` (sıfırdan büyük olmalı): FAILED ve DELIVERY_FAILED gönderide son değişiklikten bu kadar sonra alıcı bilgisi silinir; DELIVERY_FAILED gönderi bu süreden sonra firmadan sorgulanmaz. |
| `Workers__StaleRecipientRetention` | Varsayılan `180.00:00:00` (sıfırdan büyük olmalı): üst sınır; durum ne olursa olsun (takılı REQUESTED/SENDING/CREATED/IN_TRANSIT dahil) son değişiklikten bu kadar sonra alıcı bilgisi silinir. SENDING'de süre `sending_since`'tan ölçülür. |
| `Carrier__Provider` | **Zorunlu, varsayılanı yok.** Şu an yalnızca `Fake` (sahte firma) var. Boşsa ya da birebir `Fake` değilse (`fake`, ` Fake`, `Fakee` dahil) servis açılışta doğrulama hatasıyla durur. Production ortamında `Fake` seçiliyse servis açılır ama her açılışta uyarı loglanır (gerçek firma bağlantısı eklenene kadar). |
| `Carrier__Fake__DelayMs` | Sahte firmanın her çağrıdan önceki beklemesi (ms). |
| `Carrier__Fake__FailMode`, `Carrier__Fake__FailTimes` | Açılıştaki hata planı: `None`, `TimeoutBeforeCreate`, `TimeoutAfterCreate`, `Permanent`; kaç gönderi açma çağrısına uygulanacağı. |
| `Carrier__Fake__TestEndpointsEnabled` | Varsayılan `false`. `true` ve `InternalApiToken` doluysa (ve Provider=Fake) test uçları açılır. Production ortamında (`ASPNETCORE_ENVIRONMENT=Production`) `true` verilirse servis açılış doğrulamasında durur. |
| `Carrier__Fake__AutoDeliverAfter` | **GEÇİCİ, gerçek kargo bağlanınca silinecek.** Varsayılan yok (kapalı). Verilirse (ve Provider=Fake) sahte firmada açılan her yeni gönderi bu süre sonra firmada DELIVERED olur; takip sorgusu yoluyla `shipment.delivered` çıkar (2 sn'de bir, tur başına en fazla 100 gönderi). Ayar verilmeden önce açılmış gönderiler etkilenmez. Biçim `ss:dd:sn`: 20 saniye için `00:00:20` yazılır (`20` tek başına 20 gün demektir). `00:00:01` ile `1.00:00:00` arasında olmalı. Yalnızca Development ortamında (`ASPNETCORE_ENVIRONMENT=Development`) verilebilir; başka ortamda (ortam adı verilmemişse varsayılan Production) servis açılış doğrulamasında durur. Açıkken her açılışta "GEÇİCİ" uyarısı loglanır. Compose: `00:00:20`. |
| `InternalApiToken` | İç uçların sırrı (`X-Internal-Token`). Boşsa test uçları hiç eşlenmez. Loglanmaz. |
| `OTEL_EXPORTER_OTLP_ENDPOINT` | OTLP alıcısının taban adresi (compose: `http://lgtm:4318`). Boşsa izleme dışa aktarımı hiç kurulmaz (testler ve yerel çalıştırma). Doluysa izler, ölçümler ve loglar bu adrese gider. |
| `OTEL_EXPORTER_OTLP_PROTOCOL` | `grpc` (SDK varsayılanı) ya da `http/protobuf` (compose; adrese `/v1/traces`, `/v1/metrics`, `/v1/logs` eklenir). |
| `OTEL_SERVICE_NAME` | Varsayılan `cargo-service`: izlerde/ölçümlerde/loglarda servis adı. |
| `OTEL_METRIC_EXPORT_INTERVAL` | Ölçümlerin gönderilme aralığı (ms; SDK varsayılanı 60000, compose 15000). Diğer standart `OTEL_*` ayarları da OpenTelemetry SDK'sı tarafından okunur. |

Port: `8082` (`ASPNETCORE_HTTP_PORTS`).

## Sağlık uçları

- `GET /health/live` — süreç ayaktaysa her zaman 200.
- `GET /health/ready` — veritabanına bağlanılabiliyorsa 200, bağlanılamıyorsa 503. RabbitMQ'nun
  durumu ready'yi etkilemez.

## Mesajlaşma (sözleşme v1)

Tanımlar `src/CargoService/Messaging/CargoTopology.cs` içindedir; backend aynı adları aynı ayarlarla tanımlar.

- Exchange `cargo` (topic, durable, `alternate-exchange=cargo.unrouted`); `cargo.unrouted` fanout +
  aynı adlı durable kuyruk (yönlendirilemeyen mesaj kaybolmaz).
- Komut `commands.shipment.create` → kuyruk `cargo.shipment-requests` (durable,
  `x-dead-letter-exchange=cargo.dlx`, `x-dead-letter-routing-key=cargo.shipment-requests.dlq`); DLQ
  `cargo.shipment-requests.dlq` (argümansız), `cargo.dlx`'e (direct, durable) aynı adlı anahtarla bağlıdır.
  `cargo.retry` (direct, durable) yalnız `cargo.shipment-requests`'e (anahtar = kuyruk adı) bağlıdır; tanınmayan
  hatadaki yeniden yayın buradan, `mandatory` ile yapılır (yönlenemezse asıl mesaj kuyruğa geri konur).
  Servisin RabbitMQ kullanıcısının varsayılan exchange'e (`""`) yazma izni yoktur (`docker/rabbitmq/init-cargo-user.sh`).
  Eski argümanlı (`x-dead-letter-exchange=""`) kuyruktan geçiş için kök README'deki *Geçiş* adımlarına bakın.
  Bozuk/eksik alanlı ya da yasak karakterli (U+0000, kontrol karakteri, eşsiz
  vekil, U+FFFD) komut DLQ'ya gider. İşleme hatasında: geçici hata (bağlantı, zaman aşımı, 40001, 40P01)
  → 5 sn sonra kuyruğa geri konur, deneme sınırı yok; kalıcı veri hatası (SqlState sınıf 22/23) → DLQ;
  tanınmayan hata → 5 sn sonra kopyası `x-cargo-attempts` başlığı artırılarak yeniden yayınlanır,
  5. denemede DLQ. Aynı messageId ikinci kez işlenmez.
  DLQ'daki bir komut sorun giderildikten sonra elle `cargo.shipment-requests`'e geri taşınırken
  **`x-cargo-attempts` başlığı silinmelidir**; silinmezse sayaç sınırda kalır (başlık en fazla 5 sayılır)
  ve komut ilk tanınmayan hatada yeniden DLQ'ya düşer.
- **DLQ'daki kişisel veri.** DLQ'daki komutlar alıcının adını, telefonunu ve adresini taşır ve kendiliğinden
  silinmez (kuyruk tanımında TTL yoktur). Temizlik işi yalnızca veritabanını temizler; DLQ elle boşaltılır (aşağıda).
- Olaylar: `shipment.created`, `shipment.in_transit`, `shipment.delivered`, `shipment.delivery_failed`,
  `shipment.failed` (ret de `shipment.failed`, `data.status=REJECTED`). AMQP messageId = outbox satır id,
  persistent, başlıklar `x-event-version: 1` ve `traceparent`. Olaylar kişisel veri içermez; `sequence`
  gönderi başına artar.
- Yayın outbox üzerinden yapılır: satır yalnızca publisher confirm gelince `published_at` alır; RabbitMQ
  kapalıyken satırlar bekler (`attempts`/`last_error` güncellenir), bağlantı gelince gider. En az bir kez
  teslim: dinleyiciler messageId ile tekrarı ayıklar.

### DLQ'yu elle boşaltma

DLQ argümanları (`cargo.shipment-requests` üzerindeki `x-dead-letter-*`) **değiştirilmez** ve kuyruklar
silinip farklı argümanlarla yeniden tanımlanmaz: backend aynı kuyrukları aynı argümanlarla tanımlar; fark
olursa iki taraf da `PRECONDITION_FAILED` ile bağlanamaz (tek istisna, iki tarafın birlikte değiştiği sürüm
geçişidir; kök README'deki *Geçiş* adımları). Bu yüzden saklama süresi kuyruk argümanıyla değil,
elle yapılan bu prosedürle sağlanır. DLQ'ya mesaj düştüğünde (ve en geç
`Workers__StaleRecipientRetention` süresi içinde):

1. **İncele.** RabbitMQ yönetim arayüzü → Queues → `cargo.shipment-requests.dlq` → *Get messages*,
   *Ack mode: Nack message requeue true* (mesaj kuyrukta kalır). Gövdeyi ya da alıcı bilgisini bilet, sohbet
   veya loga kopyalama; nedeni anlamak için `messageId`, `orderId`, `requestNo` ve servis loglarındaki
   ret nedeni yeterlidir.
2. **Karar ver.** Sorun giderildiyse ve sipariş hâlâ gönderilecekse komutu `cargo.shipment-requests`'e geri
   taşı (`x-cargo-attempts` başlığını sil, yukarıya bak). Gönderilmeyecekse ya da backend aynı sipariş için
   "Tekrar dene" ile yeni bir komut (daha büyük `requestNo`) üretebiliyorsa mesaj atılır.
3. **Boşalt.** Kuyruğun tamamı atılacaksa:
   `rabbitmqctl purge_queue cargo.shipment-requests.dlq` (vhost farklıysa `-p <vhost>`), ya da yönetim
   arayüzünde *Purge Messages*. Tek bir mesajı atmak için *Get messages* ile *Ack mode: Automatic ack*
   kullanılır (kuyruğun başındaki mesajı alır ve siler; önce 1. adımla sırayı doğrula).
4. **Doğrula.** Kuyruk ekranında *Ready* ve *Unacked* sayılarının beklenen değere indiğini kontrol et.

## Gönderi işleri

Kargo firması çağrıları hiçbir zaman açık bir veritabanı işleminin içinde yapılmaz; her çağrı 30 sn ile
sınırlıdır. Firmanın sonucu belirsizse (zaman aşımı, ağ hatası) gönderi FAILED yapılmaz: SENDING kalır,
firmada tekrar anahtarıyla (`idempotency_key`) aranır. Böylece firmada sipariş başına tek gönderi açılır.

- **Gönderi açma** (`ShipmentWorker`): REQUESTED satırları tek bir UPDATE ile `FOR UPDATE SKIP LOCKED`
  sahiplenir (SENDING, `attempts+1`), firmada açar, sonucu satır kilitliyken ve yalnızca arada başka bir iş
  sahiplenmediyse uygular: CREATED + takip no + `shipment.created`; kesin ret → FAILED + `shipment.failed`;
  belirsiz → SENDING, `last_error`, artan geri çekilmeyle `next_attempt_at`.
- **Uzlaştırma** (`ShipmentReconciler`): `SendingStuckAfter`'dan eski ve vadesi gelmiş SENDING kayıtları
  sahiplenir, firmada arar: bulunursa CREATED; yoksa aynı anahtarla açar; belirsizse geri çekilir.
- **Takip sorgusu** (`TrackingPoller`): CREATED/IN_TRANSIT/DELIVERY_FAILED gönderileri sorgular. İzinli
  geçişler: CREATED → IN_TRANSIT/DELIVERED/DELIVERY_FAILED; IN_TRANSIT → DELIVERED/DELIVERY_FAILED;
  DELIVERY_FAILED → IN_TRANSIT/DELIVERED. DELIVERED son durumdur; izin verilmeyen geçiş yok sayılır ve
  uyarı loglanır. Her geçiş aynı işlemde olay yazar (`sequence+1`).
- **Temizlik** (`Cleanup`): 14 günden eski `processed_messages`, yayını 7 günden eski outbox satırları
  silinir (yayınlanmamış olay silinmez); teslimden 30 gün sonra, FAILED/DELIVERY_FAILED gönderide son değişiklikten
  90 gün sonra (`Workers__UndeliveredRecipientRetention`) `shipments.recipient` NULL yapılır. Üst sınır:
  durum ne olursa olsun (takılı REQUESTED/SENDING/CREATED/IN_TRANSIT dahil) son değişiklikten 180 gün
  sonra (`Workers__StaleRecipientRetention`; SENDING'de `sending_since`'tan) alıcı bilgisi silinir. Durum
  değiştirilmez: alıcısı olmayan REQUESTED gönderiyi worker, firmada bulunamayan SENDING gönderiyi
  uzlaştırıcı firmayı çağırmadan FAILED yapar ve `shipment.failed` yazar; uzlaştırıcı gönderiyi firmada
  bulursa CREATED olur. CREATED/IN_TRANSIT gönderinin takibi alıcı bilgisi olmadan sürer.

Birden fazla servis kopyası aynı anda çalışabilir (satır kilitleri ve koşullu güncellemeler çift işlemeyi
önler); temizlik tekrarlanması zararsız ifadelerden oluşur.

### Metrikler

`System.Diagnostics.Metrics` ile, `CargoService` adlı Meter'da:

- `cargo_shipments_uncertain` (gözlemlenebilir gösterge, birim `{shipment}`): 30 dakikadan uzun süredir
  sonucu belirsiz (SENDING) gönderi sayısı; uzlaştırıcının her turunda güncellenir, sıfırdan büyükse uyarı
  loglanır.

### İzleme (OpenTelemetry/OTLP)

`OTEL_EXPORTER_OTLP_ENDPOINT` doluysa (bkz. Yapılandırma) şunlar OTLP ile dışarı aktarılır; yerelde
compose'daki `lgtm` (Grafana: Tempo, Prometheus/Mimir, Loki):

- İzler: ASP.NET Core istekleri (sağlık uçları `/health/*` hariç; Docker yoklamaları iz üretmez),
  HttpClient çağrıları (şu an yok; gerçek firma bağlantısı için) ve Npgsql komutları (Npgsql'in kendi
  `Npgsql` kaynağı). Npgsql span'lerinden SQL metni (`db.query.text`) silinir; parametre değerleri zaten
  span'e konmaz. Hatayla biten Npgsql span'leri hiç gönderilmez: Postgres hata metni ve istisna değer taşıyabilir
  (alıcı adı, telefon, adres). Hata çağıranda yine yalnızca tip ve SqlState ile loglanır.
- Ölçümler: `CargoService` Meter'ı (adlar değişmez, ör. `cargo_shipments_uncertain`), `Npgsql` Meter'ı
  (bağlantı havuzu, komut süresi), ASP.NET Core/HttpClient ve .NET çalışma zamanı ölçümleri.
- Loglar: konsola yazılan satırların aynısı (aynı seviye filtreleri); bunun için yeni log eklenmez.
  Log kuralları (alıcı bilgisi ve token loglanmaz) OTLP'ye giden loglar için de geçerlidir.
  Not: istisnayla yazılan loglar (ör. ASP.NET Core'un işlenmemiş istek istisnası, çöken arka plan işi)
  OTLP'ye `exception.type`, `exception.message` ve `exception.stacktrace` alanlarıyla gider; konsoldaki
  istisna metninin aynısıdır. Servisin kendi logları istisna nesnesini loga vermez (yalnızca tipini, DB
  hatasında SqlState'ini yazar).

## Sahte kargo firması test uçları

Yalnızca `Carrier:Provider=Fake`, `Carrier:Fake:TestEndpointsEnabled=true` ve `InternalApiToken` dolu
iken vardır (aksi hâlde 404). `X-Internal-Token` yoksa/yanlışsa 401. Production ortamında
`TestEndpointsEnabled=true` ise servis hiç açılmaz.

- `POST /test/fake-carrier/shipments/{trackingNo}/status` — `{ "status": "IN_TRANSIT" | "DELIVERED" | "DELIVERY_FAILED" }` → 204 (takip no yoksa 404).
  Ardından o gönderi periyodik turu beklemeden hemen sorgulanır (`Workers__Enabled`'dan bağımsız); 204 sorgu bitince döner.
- `POST /test/fake-carrier/faults` — `{ "mode": "TimeoutAfterCreate", "times": 2 }` → 204; `mode: "None"` planı temizler.

## Şema ve veritabanı rolü

Servis yalnızca `cargo` şemasını kullanır ve `cargo_app` rolüyle bağlanır; `cargo_app` `public`
şemasındaki (backend) tablolara erişemez. Tablolar: `shipments`, `outbox_messages`,
`processed_messages`, `fake_carrier_shipments`; migration geçmişi `cargo.__ef_migrations_history`.

Rol ve şema `docker/postgres/service-roles.sql` ile kurulur. Bu betik boş bir Postgres volume'unda
`docker/postgres/init/10-service-roles.sh` tarafından otomatik çalışır (`CARGO_DB_PASSWORD` ortam
değişkeniyle; boşsa `cargo_app`'in parolası olmaz ve parolayla bağlanamaz).

**Var olan bir volume'da** (init betikleri yeniden çalışmaz) betiği elle çalıştırın; tekrar tekrar
çalıştırılabilir, üç parolanın da verilmesi gerekir:

```sh
docker compose cp docker/postgres/service-roles.sql postgres:/tmp/service-roles.sql
docker compose exec postgres psql -v ON_ERROR_STOP=1 -U eticaret_user -d eticaret \
  -v backend_password="$BACKEND_DB_PASSWORD" \
  -v iyzico_password="$IYZICO_DB_PASSWORD" \
  -v cargo_password="$CARGO_DB_PASSWORD" \
  -f /tmp/service-roles.sql
```

Alıcı bilgileri (`shipments.recipient`) kişisel veridir: loglara ve olaylara yazılmaz;
`EnableSensitiveDataLogging` açılmaz; EF Core'un istisnayı satır verisiyle loglayan hata olayları
(SaveChangesFailed, CommandError, QueryIterationFailed, TransactionError) kapalıdır, servis yalnızca istisna
tipini ve SqlState'i loglar; teslimden 30 gün, teslim edilemeyen/açılamayan gönderide 90 gün sonra silinir. Koli bilgisi (`shipments.parcel`)
firmada gönderi açmak için saklanır; firmaya giden gövdeyle birlikte loglanmaz.
