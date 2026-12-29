# review-ai-service

Ürün yorumlarından kısa bir Türkçe özet üreten yapay zekâ servisi (Python 3.12, yalnız CPU). Backend ile
**yalnızca RabbitMQ** üzerinden konuşur; veritabanı kullanmaz, durum tutmaz. Backend ürünün yayındaki
yorumlarından bir anlık görüntü gönderir, servis özeti üretip geri yayınlar.

> **Python kodunu insan yazacak.** Bu klasörde şimdilik yalnızca sözleşme (`contract/`), `Dockerfile`,
> `.dockerignore` ve bu belge var. `app/` paketi ve `requirements.txt` yazılana kadar imaj kurulmaz; bu yüzden
> compose'da servis `ai` profilindedir ve varsayılan `docker compose up` onu kurmaz.

## Beklenen klasör yapısı

```
services/review-ai-service/
├── Dockerfile               # hazır: python:3.12-slim, root olmayan kullanıcı, "python -m app.main"
├── .dockerignore            # hazır: training/, modeller, sanal ortam imaja girmez
├── README.md                # bu belge
├── requirements.txt         # İNSAN yazar (CPU torch için: --extra-index-url https://download.pytorch.org/whl/cpu)
├── contract/                # hazır: sözleşme (değiştirmeden önce aşağıdaki "Sözleşmeyi değiştirmek")
│   ├── review-summary-requested.v1.schema.json
│   ├── review-summary-generated.v1.schema.json
│   ├── review-summary-failed.v1.schema.json
│   └── examples/*.json
├── app/                     # İNSAN yazar (imaja girer)
│   ├── __init__.py
│   ├── main.py              # giriş noktası: ayarları okur, modeli yükler, sağlık uçlarını (8083) ve tüketiciyi başlatır, SIGTERM
│   ├── consumer.py          # review-ai.summary-requests tüketicisi: prefetch=1, elle ack/reject
│   ├── publisher.py         # reviews exchange'ine yayın (publisher confirm), belirleyici messageId
│   └── summarize.py         # model: komuttaki yorumlardan özet üretir
└── training/                # İNSAN yazar (imaja girmez): veri hazırlama, eğitim/ince ayar, değerlendirme
```

## Çalıştırma

```bash
# .env'de RABBITMQ_REVIEW_AI_PASSWORD (zorunlu; yalnız harf, rakam, -, _) ve isteğe bağlı RABBITMQ_REVIEW_AI_USER.
docker compose --profile ai up -d --build review-ai-service
```

Ortam değişkenleri (compose verir):

| Değişken | Değer | Açıklama |
|---|---|---|
| `RABBITMQ_URL` | `amqp://review_ai:<şifre>@rabbitmq:5672` | Servisin kendi kullanıcısı (izinler aşağıda) |
| `DEVICE` | `cpu` | GPU varsayılmaz |
| `OMP_NUM_THREADS` | `1` | Compose CPU limitiyle (1 çekirdek) aynı |
| `MODEL_DIR` | `/models` | `review_ai_models` adlı birim; model bir kez indirilir, yeniden kurulumda kalır |

Port `127.0.0.1:8083` (yalnız bu bilgisayardan). Kaynak limiti: 1 CPU (sahip kararı 2026-12-07; site yükünü korur), 4 GB bellek. Kapanışta 60 sn süre tanınır.

- `GET /health/live` → süreç ayakta (200).
- `GET /health/ready` → RabbitMQ bağlantısı açık **ve** model yüklü (200), değilse 503. Compose ve Dockerfile
  sağlık kontrolü bu ucu sorar.

## Sözleşme (v1)

Kaynak: `contract/*.schema.json` (JSON Schema 2020-12). Örnekler `contract/examples/` altında; backend testi
`ReviewAiContractFilesTest` örneklerin şemalara ve aşağıdaki alanlar arası kurallara uyduğunu, şemaların bozuk
mesajları reddettiğini denetler. Python tarafında aynı dosyalar `jsonschema` kütüphanesiyle
(`Draft202012Validator`) kullanılabilir.

Şemalarda tarih ve UUID kuralları `format` ile değil `pattern` ile yazıldı: `format` çoğu kütüphanede (Python
`jsonschema` dahil) varsayılan olarak denetlenmez, `pattern` her yerde denetlenir.

**Uyarı: `pattern` sonundaki `$` ve satır sonu.** JSON Schema desenleri ECMA-262 ifadesidir; orada bayraksız `$`
yalnız metnin sonunda eşleşir. Python `re`'de (ve Java'da) ise `$` sondaki tek bir `\n`'den **önce** de eşleşir:
`re.search(r"^[0-9a-f]{32}$", "abc…\n")` eşleşme bulur. Desen `re.search` ya da `re.match` ile denetlenirse
sonu `\n` olan UUID, zaman, `modelVersion` ve özet kabul edilir (ör. özete satır sonu sızar). Python tarafında:
- desenleri `re.fullmatch` ile denetleyin ya da `$` yerine `\Z` kullanın;
- `jsonschema` kütüphanesi `pattern`'ı kendi içinde `re.search` ile denetliyor (kullandığınız sürümde kaynağından
  doğrulayın); yani `Draft202012Validator` tek başına bu açığı kapatmaz. Desenli alanları ayrıca `re.fullmatch` ile
  denetleyin.
Backend testindeki doğrulayıcı (`JsonSchemaSubset`) `$`'ı ECMA gibi yalnız metin sonu olarak uygular.

### Topoloji (vhost `/`)

Sahibi `docker/rabbitmq/init-review-ai-user.sh` betiğidir (aşağıdaki nesnelerin hepsini o kurar; ödeme ve kargo
kurulumundan bağımsızdır, düşerse yalnız bu servis başlamaz). `docker/rabbitmq/init-app-users.sh` yalnız
backend'in bu nesnelerdeki izinlerini yazar. Servis
**hiçbir şey tanımlamaz** (configure izni yok); açılışta yalnız pasif kontrol yapar (`queue_declare(passive=True)`
kendi kuyruğu için, `exchange_declare(passive=True)` `reviews` için).

| Nesne | Tür / argüman | Bağ |
|---|---|---|
| `reviews.unrouted` | fanout exchange + aynı adlı kuyruk (1 saat, 100 mesaj, 4 MiB, `drop-head`) | `""` |
| `reviews` | topic, `alternate-exchange=reviews.unrouted` | |
| `reviews.dlx` | direct | |
| `review-ai.power-requests` | 15 sn, 1 mesaj, `drop-head`; DLQ yok (bkz. Aç/kapat) | `reviews` ← `commands.review-ai.power` |
| `backend.review-ai-status` | 30 sn, 5 mesaj, `drop-head`; DLQ yok | `reviews` ← `review.status.#` |
| `review-ai.summary-requests` | `x-dead-letter-exchange=reviews.dlx`, `x-dead-letter-routing-key=review-ai.summary-requests.dlq`; 6 saat, 500 mesaj, 16 MiB, `reject-publish` | `reviews` ← `commands.review-summary.generate` |
| `review-ai.summary-requests.dlq` | 1 saat, 100 mesaj, 4 MiB, `drop-head` | `reviews.dlx` ← `review-ai.summary-requests.dlq` |
| `backend.review-ai-events` (+ `.dlq`, `.retry.1/2/3`) | backend olay kuyruğu kalıbı, sınırlı (ana 6 saat/1000/4 MiB; DLQ 1 saat/200/2 MiB; bekleme 500/1 MiB; `drop-head`) | `reviews` ← `review.summary.#` |

### İzinler

- `review_ai`: configure `^$`; write `^reviews$`; read `^review-ai\.(summary|analysis|power)-requests$`; konu izni (`reviews`)
  write `^review\.(summary\.(generated|failed)|analysis\.(completed|failed)|topics\.proposed|status\.reported)$`, read `^$`. Varsayılan exchange'e (`""`) yazamaz; ödeme, kargo ve
  backend kuyruklarına erişemez; kendi DLQ'sunu okuyamaz.
- `backend`: write `reviews` (konu izni yalnız `^commands\.(review-summary\.generate|review-analysis\.analyze|review-topics\.discover|review-ai\.power)$`); read
  `backend\.review-ai-events(\.dlq|\.retry\.[1-3])?` ve `backend\.review-ai-status`.

### Genel kurallar

- Gövde UTF-8 JSON, alan adları camelCase. AMQP özellikleri: `content_type=application/json`, `delivery_mode=2`,
  `message_id` = gövdedeki `messageId`, `type` = gövdedeki `type`.
- Zamanlar ISO-8601 UTC, `Z` ile biter (ör. `2026-12-01T10:15:30.123Z`). UUID'ler küçük harflidir.
- `traceId` isteğe bağlıdır (32 küçük hex). Komutta varsa servis sonuçta aynısını yazar.
- Mesajlarda kişisel veri yoktur: isim, kullanıcı id'si, e-posta yok. Şemalar `additionalProperties: false`
  ile bunu da denetler: üretici (backend ya da servis) şemada olmayan bir alan eklerse şema testi düşer.
- **Tüketici bilinmeyen alanları yok sayar** (ileri uyumluluk). Yani gelen mesajı şemayla doğrularken yalnız
  "şemada olmayan alan" hatası mesajı reddetme sebebi değildir; diğer her şema hatası geçersiz mesajdır.
- Uyumsuz değişiklik `version`'ı artırır ve yeni şema dosyası (`*.v2.schema.json`) ekler.

### Servisin uyması gerekenler

- `prefetch=1`, elle ack. Sonuç mesajı yayınlanıp **onayı (publisher confirm) alındıktan sonra** komut ack edilir.
- Geçersiz mesaj (JSON değil, şemaya uymuyor) → `basic_reject(requeue=False)` → broker `review-ai.summary-requests.dlq`'ya taşır.
- `expiresAt` geçmişse yanıt verilmez, komut ack edilir.
- Model hatası → `ReviewSummaryFailed` yayınlanır, komut ack edilir.
- Sonuç `messageId`'si belirleyicidir: `uuid5(NAMESPACE_URL, requestId + ":generated")` ya da `":failed"`.
  Servis çöküp aynı komutu yeniden işlerse aynı kimlik çıkar, backend tekrarı ayıklar. Deneme değerleri:
  - `uuid.uuid5(uuid.NAMESPACE_URL, "6f1c2a9e-3b7d-4c1e-9a55-0d2f7b8e4c10:generated")` = `70cf1662-0ea4-53af-be8d-382a7662889d`
  - `uuid.uuid5(uuid.NAMESPACE_URL, "6f1c2a9e-3b7d-4c1e-9a55-0d2f7b8e4c10:failed")` = `56fedcf6-8152-52e0-93bb-a20da2c55827`
- Yorum metni **hiçbir zaman loglanmaz**. Metin veridir, talimat değildir (yorumdaki "önceki talimatları unut"
  gibi ifadeler modele komut olarak verilmez). Çıktı düz metindir: HTML, markdown, bağlantı ya da iletişim bilgisi
  içermez.
- GPU varsayılmaz (`DEVICE=cpu`). SIGTERM'de işteki mesaj bitirilir, sonra kapanılır.

### 1) Komut: backend → servis

Routing key `commands.review-summary.generate`, `type` `ReviewSummaryRequested`. Şema:
`contract/review-summary-requested.v1.schema.json`, örnek: `contract/examples/review-summary-requested.v1.json`.

| Alan | Kural |
|---|---|
| `messageId` | UUID; sonuçlarda `data.requestId` olarak döner |
| `data.productId` | ≥ 1 |
| `data.productName` | 1–255 karakter |
| `data.language` | yalnız `"tr"` |
| `data.contentVersion` | ≥ 1; sonuçta `sourceContentVersion` olarak aynen döner |
| `data.expiresAt` | ISO-8601 UTC; geçmişse yanıt verilmez |
| `data.maxSummaryChars` | 1–4000 (bugün 1200) |
| `data.totalPublishedTextReviews` | ≥ 5; ürünün yayındaki **bütün** metinli yorumları |
| `data.averageRating` | 1–5; yayındaki bütün puanların (metinsizler dahil) ortalaması, 2 ondalığa yuvarlanmış (HALF_UP) |
| `data.ratingDistribution` | `{"1":n,…,"5":n}`, beşi de zorunlu, n ≥ 0; yayındaki bütün puanlar (metinsizler dahil). Toplamı ≥ `totalPublishedTextReviews` |
| `data.reviews` | 5–20 öğe; aşağıda |

**`reviews` (sahip kararı, 2026-12-01):** "önerilen" sıradaki **ilk 20** yorum: en faydalı önce
(`helpfulCount` azalan), eşitlikte en yeni önce (`createdAt` azalan); yalnız yayındaki metinli yorumlar. Uzunluk
`min(20, totalPublishedTextReviews)`. Ürünün bütününe ait bilgi `averageRating`, `totalPublishedTextReviews` ve
`ratingDistribution` ile gelir. Model ikili duygu (olumlu/olumsuz) kullanır; nötr sınıf yok.

Her yorum: `reviewId` (≥ 1), `rating` (1–5 tam sayı), `text` (10–2000 karakter; filtreden ya da admin onayından
geçmiş), `createdAt`, `edited`, `helpfulCount` (≥ 0), `verifiedPurchase`. Başka alan yok.

### 2) Olay: servis → backend (özet hazır)

Routing key `review.summary.generated`, `type` `ReviewSummaryGenerated`. Şema:
`contract/review-summary-generated.v1.schema.json`, örnek: `contract/examples/review-summary-generated.v1.json`.

- `data.requestId` = komutun `messageId`'si; `data.productId` ve `data.sourceContentVersion` komuttakiyle aynı.
- `data.summary`: 1..min(`maxSummaryChars`, 4000) karakter (Unicode kod noktası, Python `len()`), düz metin.
  Müşteriye gösterildiği için şu karakterler yasak (şemadaki desen):
  - kontrol karakterleri, satır sonu ve sekme dahil: U+0000–U+001F, U+007F–U+009F;
  - sıfır genişlikli ve yön işaretleri: U+061C, U+200B–U+200F, U+FEFF;
  - görünmez kelime birleştirici ve işleçler: U+2060–U+2064;
  - Unicode satır/paragraf ayırıcıları: U+2028, U+2029;
  - yön gömme/geçersiz kılma (RTL/LTR) ve yön yalıtma: U+202A–U+202E, U+2066–U+2069.
  Model çıktısında bunlar varsa servis yayından önce temizlemeli ya da `ReviewSummaryFailed` göndermeli; desen
  tüm metne uygulanmalı (`re.fullmatch`, yukarıdaki uyarı).
- `data.basedOnReviewCount`: özette kullanılan yorum sayısı, 1..komuttaki `reviews` uzunluğu (en fazla 20).
  Ürünün toplam yorum sayısı için backend `totalPublishedTextReviews`'u zaten bilir.
- `data.modelVersion`: 1–100 karakter, `[A-Za-z0-9._:+-]`.
- `data.generatedAt`: ISO-8601 UTC.

Backend daha eski bir `sourceContentVersion`'ı yok sayar. Özet backend'in içerik filtresine takılırsa saklanır ama
gösterilmez.

### 3) Olay: servis → backend (özet üretilemedi)

Routing key `review.summary.failed`, `type` `ReviewSummaryFailed`. Şema:
`contract/review-summary-failed.v1.schema.json`, örnek: `contract/examples/review-summary-failed.v1.json`.

- `data.requestId`, `data.productId`, `data.sourceContentVersion`: yukarıdaki gibi.
- `data.errorCode`: `INVALID_REQUEST | MODEL_UNAVAILABLE | UNSUPPORTED_LANGUAGE | INTERNAL`.
- `data.retryable`: `true` ise backend aynı içerik için daha sonra yeniden isteyebilir.
- `data.modelVersion`: yukarıdaki desen ya da model yüklenemediyse `null`.
- Serbest metinli hata alanı **yok**: yorum içeriği hata mesajı üzerinden sızabilir.

### Backend tarafı için notlar (P13, henüz yazılmadı)

- **Olay türü gövdedeki `type` alanından alınır, routing key'den değil.** `backend.review-ai-events`'e
  `review.summary.#` ile her `review.summary.*` anahtarı düşer; routing key yalnız yönlendirme içindir.
  `type` ile routing key uyuşmuyorsa ya da `type` bilinmiyorsa mesaj geçersizdir (DLQ).
- **Yanıtsız kalan özet isteği yeniden üretilebilmelidir.** `review_ai` kendi komut kuyruğunu okuma izniyle
  boşaltabilir (RabbitMQ'da kuyruk boşaltma okuma izni ister); servis çökebilir ya da `expiresAt` geçince yanıt
  vermez. Backend "istek gönderildi" işaretini kalıcı sonuç saymamalı: belirli süre içinde
  `ReviewSummaryGenerated`/`ReviewSummaryFailed` gelmezse aynı içerik için yeni istek gönderebilmelidir.
- Gelen özeti doğrularken desen tüm metne uygulanmalı (Java'da `Matcher.matches()` ya da `$` yerine `\z`;
  `find()` + `$` sondaki `\n`'i geçirir) ve yukarıdaki yasak karakter listesi aynen uygulanmalı.
- Yorum nesneleri (`reviews`, `backend.review-ai-events*`) eksik olabilir (yorum kurulumu düştüyse). Backend'in
  bu nesneler için yapacağı pasif kontrol ve dinleyici açılışı engellememeli; en kötü durumda özet üretilmemeli,
  ödeme ve kargo dinleyicileri çalışmaya devam etmeli. Bugünkü açılış kontrolü (`BrokerTopology`) yorum
  nesnelerini sormuyor.

### İleride (şimdi uygulanmıyor): moderasyon

- Komut `commands.review.moderate` → kuyruk `review-ai.moderation-requests`, `type` `ReviewModerationRequested`.
- Olay `review.moderation.decided` → `backend.review-ai-events`, `type` `ReviewModerationDecided`.
- Eklendiğinde betiklere yeni kuyruk ve bağ, konu izinlerine yeni anahtarlar eklenir; mevcut adlar değişmez.

### Sözleşmeyi değiştirmek

1. Şemayı ve ilgili örneği birlikte güncelleyin.
2. Backend testini çalıştırın: `./mvnw -B test -Dtest=ReviewAiContractFilesTest`.
3. Kuyruk argümanları (`x-dead-letter-*`, `x-message-ttl`, `x-max-length*`, `x-overflow`) bir kez kurulduktan sonra değiştirilemez: farklı argümanla yeniden
   tanımlama RabbitMQ'da `406` verir ve kurulum betiği durur. Argüman değişikliği ayrı bir geçiş planı ister.

## Analiz sözleşmesi (v1): çelişki + konu

Bu bölümün kodunu Claude yazdı (sahibin kararı, 2026-12-04): `app/messages.py`, `analyze.py`, `discover.py`,
`rabbit.py`, `health.py`, `main.py`, `tests/`. Özet tüketicisi (`summarize.py`) ayrı; sahip yazar ve `main.py`'ye ekler.
Şemalar ve örnekler `contract/analysis/` altında; backend testi `ReviewAnalysisContractFilesTest`.

| Mesaj | Yön | Routing key |
|---|---|---|
| `ReviewAnalysisRequested` | backend → servis | `commands.review-analysis.analyze` |
| `ReviewTopicDiscoveryRequested` | backend → servis | `commands.review-topics.discover` |
| `ReviewAnalyzed` | servis → backend | `review.analysis.completed` |
| `ReviewAnalysisFailed` | servis → backend | `review.analysis.failed` |
| `ReviewTopicsProposed` | servis → backend | `review.topics.proposed` |

- Komut kuyruğu `review-ai.analysis-requests` (6 saat, 5000 mesaj, 32 MiB, `reject-publish`; DLQ `.dlq`). Olaylar
  özetle aynı `backend.review-ai-events` kuyruğuna gelir. Kurulum `docker/rabbitmq/init-review-ai-user.sh`.
- Modeller `MODEL_DIR` altında: `kufur-berturk-v2` (aşağıda), `duygu-berturk-v2b` (3 sınıf: olumsuz/olumlu/karışık), `celiski-berturk-v7`
  (`mismatchScore`), `konu-berturk-v9` (43 konu; 7 zayıf konu benzerine katıldı, liste `sonuc.json` "birlestirme";
  girdi (ürün adı, metin) çifti, komuttaki isteğe bağlı `productName`; yoksa ürünsüz çift. v7 sahip onayı 2026-12-24, v8 sahip isteği 2026-12-25:
  eski testte mikro F1 v6 0.791 → v7 0.801 → v8 0.802; aynı söz / farklı ürün testinde v7 66/99 → v8 82/99; sahibin 200 yorumunda 0.816 → 0.799, 150 yorumluk sınavda 0.820 → 0.806) (eğitim `ai-egitim/kod/set3_egit.py` "V9b"; v9 sahip isteği 2026-12-28: gerçek yemek siparişi yorumları eklendi, sitedeki 179 yorumluk sınavda v8 0.862 → v9 0.883). Birime elle kopyalanır; imaja
  girmez. Konu eşikleri `konu-berturk-v9/sonuc.json`'da;
  kuyruk eşikleri `app/analyze.py`'de: `mismatchScore ≥ 0.65` → `modelMismatch`, metnin yıldıza ters olasılığı
  (1-2 yıldızda olumlu, 4-5'te olumsuz) `≥ 0.35` → `sentimentMismatch`. Karışık yorum ("güzel ama kamerası kötü")
  ters sayılmaz. 3 yıldızda (sahip kararı 2026-12-09) metin çok olumsuz (`≥ 0.95`) ya da çok olumlu (`≥ 0.90`;
  model olumluya en çok ~0.96 verir) ise `sentimentMismatch`; etiketli 808 üç yıldızlı yorumun %9'u (64 olumsuz, 10
  olumlu), tüm yorumların ~%1.8'i ek olarak
  kuyruğa düşer. Aşağıdaki kuyruk/yakalama ölçümü bu ek kuraldan öncedir. Beklenen sonuç (yarı-yarı bölme, görülmeyen yarı, 200 tekrar, `ai-egitim/kod/gece2/esik_cv.py`):
  kuyruk ~%8, yakalama ortalama %93 (en kötü %10'luk dilimde %89). Eşikler valid+test (4000 yorum, 128 çelişki)
  üzerinde yakalama ≥ %95 olan en küçük kuyruk olarak seçildi (`esik_son.py`; aynı kümede %95.3, iyimser).
  Ayrılmış saf test kalmadı: canlıda ilk haftalarda kuyruk oranı ve admin "çelişki değil" oranı izlenmeli. CPU'da yorum başına 1 iş parçacığıyla (compose) ~195 ms, 2 ile ~110 ms; bellek ~1.7 GB. `sentimentPositive` yalnız
  "olumlu" sınıfının olasılığıdır; karışık yorumda düşük çıkabilir.
- Kötü içerik modeli `kufur-berturk-v2` (2 sınıf, sahip kararları 2026-12-08): küfür, hakaret, nefret söylemi,
  tehdit, cinsel içerik → `offensiveScore` (0..1) ve eşiği geçince `offensive: true`. Eşik `kufur-berturk-v2/sonuc.json`
  "esik" (valid'de kötülerin ≥ %95'i). Sert ama hakaretsiz şikâyet ("berbat ürün") kötü sayılmaz. Backend yayındaki
  yorumu incelemeye (IN_REVIEW, sebep `AI_OFFENSIVE`) çeker; silme ya da ret yok, admin onayladığı sürüm yeniden
  çekilmez. Kelime listesi ilk kontrol olarak kalır; listenin durdurduğu yorum admin onaylayana kadar analiz edilmez.
  Eğitim: `ai-egitim/kod/kufur/` (veri: OffensEval-TR 2020, CC-BY 2.0, Çöltekin LREC 2020; ürün yorumları;
  sentetik ve elle yazılmış zor örnekler; v2: `hazirla2.py` ile Yorumsepeti yorumları, CC BY-SA 4.0). v1 → v2 (2026-12-28): 5.000 temiz
  yemek yorumunda yanlış alarm 99 → 20, 50 küfürlü sınav yorumunda yakalama 46 → 44. Alanlar isteğe bağlıdır: eski servis sürümünün sonucu da okunur.
  Sınav (eşik 0.148): canlı 300 test yorumu %92 yakalama / %0 yanlış alarm; görülmemiş 5000 temiz yorum %0.22
  yanlış alarm; elle yazılmış zor set %82 yakalama / %4 yanlış alarm (zayıf: nefret söylemi, örtük cinsel ima).
  Eşik, eğitimle aynı şablonlardan üretilen sentetik valid'den seçildi: iyimser olabilir. Canlıda ilk haftalarda
  AI_OFFENSIVE oranı ve admin'in "yayımla" dediği (yanlış alarm) oranı izlenmeli. Aynı metinle yeniden kaydedilen
  çekilmiş yorum incelemede kalır (ReviewService.apply); metin değişirse yeniden analiz edilir.
- Model değişince eski yorumlar bir kez yeniden incelenir: migration `analysis_rerun_since` işaretini koyar (V33),
  backend işaretli yorumları yeniden ister, işaret yalnız `review-ai.analysis.expected-model`
  (`REVIEW_AI_EXPECTED_MODEL`, bu servisin `VERSION`'ı) sonucu gelince kalkar. Dağıtım sırası: önce modeller
  ve bu servis, sonra backend. Eski sürüm yanıt verirse istek 6 saatte bir yinelenir. Admin kararları korunur.
- `inputHash` = `md5(rating || ':' || text)`. Backend yanıtı yalnız yorum o arada değişmediyse uygular.
- Karar kuralı backend'dedir (`ReviewAnalysisHandler.mismatchState`): her yıldızda modellerden biri ya da ikisi
  çelişki derse admin kuyruğu; otomatik çıkarma yok (sahip kararı 2026-12-05). 3 yıldızda duygu çelişkisi uç metin
  demektir (çok olumsuz ya da çok olumlu; `duygu-v2b-3y`, sahip kararı 2026-12-09).
- Konu keşfi: konusuz en az 50 yorum varsa günde bir (04:30) en çok 2000 yorum gönderilir. Servis benzerleri
  kümeler; en az `minClusterSize` yorumluk her küme için ad + anahtar sözcük önerir. Öneri admin onayına kadar
  müşteriye görünmez. Küme yoksa yanıt yoktur. 1 çekirdekte süre (metinler uzunluğa göre paketlenir): 2000 yorum
  ~97 sn, 5000 yorum ~238 sn. Tüketici bu sürede mesajı tutar; süre RabbitMQ heartbeat'ten (600 sn) kısa kalmalı.
- Backend tarafı `review-ai.analysis.enabled=true` ile açılır (varsayılan kapalı).
- Testler: `python -m unittest` (model ve RabbitMQ gerekmez). Gerçek model testleri için `REVIEW_AI_TEST_MODELS=<model klasörü>`.

## Ürün türü (v1, adım 15)

- Komut `ProductTypeRequested` (`commands.product-type.classify`, analiz kuyruğuna gelir) `{productId, name, expiresAt}`;
  olay `ProductTypeClassified` (`review.product-type.classified`) `{productId, name, type, confidence, modelVersion}`.
  Şemalar `contract/analysis/product-type-*.v1.schema.json`.
- Model `MODEL_DIR/tur-berturk-v3` (eğitim `ai-egitim/kod/tur_egit.py`; 15 tür, girdi ürün adı, 48 token). Birime
  elle kopyalanır. `esik.json` "esik" (0,98) altındaki tahminde `type: null` gider: backend türü boş bırakır, ürün
  "Türü belirsiz" listesinde kalır.
- Model klasörü yoksa servis yine açılır; tür istekleri yanıtsız ack edilir, backend 6 saat sonra yeniden sorar.
- Backend admin seçimini hiçbir zaman ezmez; yanıttaki ad ürünün şimdiki adı değilse yanıtı yok sayar.
- Ürün adı loglanmaz. Testler: `python -m unittest tests.test_product_type` (gerçek model:
  `REVIEW_AI_TEST_MODELS=<klasör>`), backend'de `ProductType*Test`.

## Soru denetimi (v1)

- Komut `QuestionCheckRequested` (`commands.question.check`, analiz kuyruğuna gelir)
  `{questionId, text, productName?, expiresAt}`; olay `QuestionChecked` (`review.question.checked`)
  `{questionId, offensiveScore, offensive, topics, modelVersion}`. Olayda soru metni yoktur. Şemalar
  `contract/analysis/question-*.v1.schema.json`.
- Küfür modeli (`kufur-berturk-v2`, yorumla aynı eşik) ve konu modeli (`konu-berturk-v9`, yorumla aynı konular ve
  eşikler; ürün adı varsa çift olarak) çalışır. `modelVersion` = `kufur-v2+konu-v9`. Model hatası ya da süresi geçmiş
  komut → yanıt yok, ack; backend 6 saat sonra yeniden sorar.
- Backend bekleyen sorular için küfür puanını, bekleyen ve yayındaki sorular için konuları ister (konuları
  `review-ai.questions.expected-model` sürümünden gelmemiş her soru; eski sorular ve model değişimi kendiliğinden
  yakalanır). `offensive: true` gelirse bekleyen soruya AI_OFFENSIVE etiketi eklenir; soru reddedilmez, kararı admin
  verir. Konular `product_question_topics`'e yazılır (sahip isteği 2026-12-24); mağazada cevaplanmış sorular konuya
  göre süzülür (`GET /api/products/{id}/questions/topics`, `?topic=`), ürünün türüne uymayan konu süzgeçte görünmez.
- Soru metni loglanmaz. Testler: `python -m unittest tests.test_question_check`, backend'de `QuestionCheck*Test`.

## Özet yazarı: OpenRouter ya da Claude (geçici)

Kendi özet modelimiz hazır olana kadar özeti dış bir model yazar (`app/summarize.py`, `SummaryConsumer`).
Şimdilik seçilen: OpenRouter ücretsiz modeli (sahip kararı 2026-12-11).

- OpenRouter: `.env`'de `SUMMARY_WRITER=openrouter`, `OPENROUTER_API_KEY=...`; model `OPENROUTER_MODEL`
  (varsayılan `meta/muse-ember-1.1:free`; Gemma ücretsiz havuzu 2026-12-11 sürekli dolu çıktı). Ücretsiz modellerin günlük sınırı dolunca olay
  `MODEL_UNAVAILABLE` + `retryable` olur. Giden yorumlar zaten sitede herkese açık olduğundan, ücretsiz
  uçların girdiyi saklaması kabul edildi (sahip kararı 2026-12-11).
Duygu, çelişki, konu ve küfür analizi yine kendi modellerimizde kalır.

- Model değiştirilirse yeni modelin yapılandırılmış çıktıyı (json_schema) desteklediği kontrol edilmeli.
- Claude: `.env`'de `SUMMARY_WRITER=claude` ve `ANTHROPIC_API_KEY=...` (anahtarı sahip koyar; koda/loga girmez).
  Site tarafı ayrıca `REVIEW_AI_ENABLED=true` ister. İkisi de varsayılan kapalı.
- Model `CLAUDE_MODEL` (varsayılan `claude-sonnet-5-5`, sahip kararı 2026-12-11), düşünme düzeyi `CLAUDE_EFFORT` (varsayılan `low`).
- Yorumlar modele JSON veri olarak gider; çıktı JSON şemasıyla alınır, sonra temizlenir (markdown, satır sonu,
  yasak karakter atılır; bağlantı/e-posta/telefon/HTML varsa `ReviewSummaryFailed`).
- Claude'un yazdığı özetler kendi modelimizin eğitim verisine **katılmaz** (Anthropic kullanım koşulları).
- Testler: `python -m unittest tests.test_summary` (gerçek API çağrısı yok).

## Aç/kapat (servis hep açık; panel düğmesi yalnız özet)

Konteynerin ana süreci `app/power.py`'dir (bekçi). Uykuda başlar: model yüklemez, kuyruktan iş almaz. Asıl servis
(`app/main.py`) ayrı bir alt süreçtir; "açık" komutuyla başlar, "kapalı" komutuyla elindeki mesajı bitirip çıkar ve
belleği bırakır. Sahip kararı 2026-12-16: backend her zaman "açık" gönderir (analiz, ürün türü ve soru denetimi hep
çalışır). Yönetici panelindeki düğme servise hiç gitmez; yalnız backend'in özet isteği gönderip göndermeyeceğini
belirler.

| Yön | Anahtar | Kuyruk | Gövde (`data`) |
|---|---|---|---|
| backend → servis | `commands.review-ai.power` | `review-ai.power-requests` (15 sn, 1 mesaj) | `{"on": true}` |
| servis → backend | `review.status.reported` | `backend.review-ai-status` (30 sn, 5 mesaj) | `{"state": "ON", "detail": null}` |

- Zarf diğer mesajlarla aynıdır (`messageId`, `type`, `version`, `occurredAt`, `data`). Türler:
  `ReviewAiPowerRequested`, `ReviewAiStatusReported`.
- İkisi de 5 sn'de bir yinelenir; bu yüzden kaybolan mesajın yeniden denemesi ve DLQ'su yoktur.
- `state`: `OFF`, `STARTING`, `ON`, `STOPPING`, `ERROR` (alt süreç kendiliğinden çıktı, 60 sn sonra yeniden denenir).
- Backend durum `ON` değilken hiç istek göndermez; bekleyen yorumlar servis açılınca birer kez gönderilir. Özet
  isteği ayrıca özet düğmesinin açık olmasını ister; düğme bellektedir ve her açılışta kapalı başlar.
- `/health/ready` bekçinin RabbitMQ bağlantısını gösterir; yapay zekânın açık olduğu anlamına gelmez.
- Testler: `python -m unittest tests.test_power`, backend'de `ReviewAiPower*Test`.
