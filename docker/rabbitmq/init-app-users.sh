#!/bin/sh
# Ödeme tarafının ORTAK RabbitMQ topolojisini ve backend, iyzico-service ve yönetim paneli kullanıcılarını
# kurar (her "up"ta çalışır, tekrar çalıştırılabilir). Yönetim HTTP API'si yönetici kullanıcıyla
# (RABBITMQ_ADMIN_USER) kullanılır; yöneticiye, cargo ve review_ai kullanıcılarına dokunulmaz.
# init-cargo-user.sh'den SONRA çalışır: backend.shipment-events onun tanımladığı "cargo" exchange'ine bağlanır
# (exchange yoksa bağ 404 ile düşer ve betik durur).
# Yorum yapay zekâsı nesnelerine (reviews*, backend.review-ai-events grubu) bu betik DOKUNMAZ; onları
# init-review-ai-user.sh kurar. Yorum kurulumu düşse ya da hiç çalışmasa da bu betik ve ödeme/kargo çalışır.
# Burada yalnız backend'in o nesnelerdeki izinleri yazılır: vhost izni (nesnenin var olmasını gerektirmez) ve
# "reviews" konu izni (yalnız exchange varsa; yoksa kaydı init-review-ai-user.sh yazar, bkz. betiğin sonu).
#
# Topolojinin sahibi bu betiklerdir: servisler (backend, iyzico-service) yalnız pasif kontrol yapar, hiçbir
# şey tanımlamaz. Yalnız PUT/POST kullanılır; SİLME (DELETE) ve BOŞALTMA (purge) YOKTUR. Var olan bir kuyruk
# ya da exchange farklı ayarlarla duruyorsa RabbitMQ 406 döner, betik durur ve servisler başlamaz (veri
# kaybı yerine durma). Ayarlar eski koddaki tanımlarla (PaymentEventTopology.java, CargoTopology.java,
# charge-requests.consumer.ts, outbox-relay.ts; a9da521) birebir aynıdır.
#
# Topoloji (vhost "/"; "Q" = backend.payment-events ve backend.shipment-events için ayrı ayrı; aynı kalıptaki
# backend.review-ai-events grubunu init-review-ai-user.sh kurar):
#   exchange payments.unrouted     fanout
#   queue    payments.unrouted     argümansız; payments.unrouted'a "" ile bağlı
#   exchange payments              topic, alternate-exchange = payments.unrouted
#   queue    iyzico.charge-requests argümansız; payments'a "commands.payment.charge" ile bağlı
#   queue    Q                     x-dead-letter-exchange="", x-dead-letter-routing-key=Q.dlq
#                                  (payment: payments'a "payment.#", shipment: cargo'ya "shipment.#" ile bağlı)
#   queue    Q.dlq                 argümansız
#   queue    Q.retry.1 / .2 / .3   x-message-ttl 5000 / 30000 / 120000 (tamsayı), x-dead-letter-exchange="",
#                                  x-dead-letter-routing-key=Q (süre dolunca ana kuyruğa döner)
#
# İzinler (vhost "/"; https://www.rabbitmq.com/docs/access-control):
# backend (etiket yok, yalnız AMQP)
#   configure  ^$                          → tanımlayamaz, silemez, bağlayamaz
#   write      amq.default                 → bekleme kuyruklarına / DLQ'ya yazma, DLQ'dan tekrar işleme ("")
#              payments, cargo, reviews    → komut yayını (konu izniyle yalnız commands.* anahtarı)
#   read       backend.{payment,shipment,review-ai}-events[.dlq] → tüketim, DLQ'dan basicGet
#              backend.review-ai-status    → yorum yapay zekâsının bildirdiği durum (aç/kapat butonu)
#              backend.{payment,shipment,review-ai}-events.retry.1-3 → yalnız pasif varlık kontrolü (rabbitmq 4'te pasif
#                                          declare okuma ya da yazma izni ister); eksik bekleme kuyruğuna ""
#                                          ile yapılan yayın onaylanıp kaybolurdu. Kart bilgisi içermez.
#              iyzico.charge-requests YOK (kart bilgili ödeme komutları), *.unrouted YOK,
#              review-ai.summary-requests YOK (yapay zekâ servisinin komut kuyruğu)
#   topic      payments: write ^commands\.payment\.charge$          read ^$
#              cargo:    write ^commands\.shipment\.create$         read ^$
#              reviews:  write ^commands\.(review-summary\.generate|review-analysis\.analyze|review-topics\.discover|review-ai\.power)$ read ^$
#              → backend payments/cargo/reviews exchange'lerine payment.* / shipment.* / review.summary.* YAYINLAYAMAZ.
#              Kabul edilen risk: amq.default yazma izni (tekrar deneme/DLQ için şart) ile backend kendi
#              backend.*-events kuyruklarına doğrudan mesaj bırakabilir. Bu şifre backend veritabanı şifresiyle
#              aynı yerde durur; onu ele geçiren siparişi zaten doğrudan değiştirebilir.
# iyzico (etiket yok, yalnız AMQP)
#   configure  ^$
#   write      payments                    → olay yayını (konu izniyle yalnız payment.*)
#   read       iyzico.charge-requests      → komut tüketimi
#   topic      payments: write ^payment\.[a-z_]+$  read ^$ → ödeme komutu yayınlayamaz
# panel (etiket monitoring: yönetim arayüzünde kuyrukları ve sayıları görür)
#   configure / write / read  ^$ (hiçbir kaynak) → mesaj okuyamaz, yayınlayamaz, tanım değiştiremez.
#   vhost'ta izin kaydı olması gerekir; yoksa arayüz "/" vhost'unun kuyruklarını listelemez.
# Konu izni kaydı olmayan bir topic exchange her anahtara izin verir; bu yüzden yazma izni olan her
# kullanıcı/topic exchange çifti için kayıt yazılır.
set -eu

: "${RABBITMQ_ADMIN_USER:?RABBITMQ_ADMIN_USER gerekli}"
: "${RABBITMQ_ADMIN_PASSWORD:?RABBITMQ_ADMIN_PASSWORD gerekli}"
: "${BACKEND_USER:?BACKEND_USER gerekli}"
: "${BACKEND_PASSWORD:?BACKEND_PASSWORD gerekli}"
: "${IYZICO_USER:?IYZICO_USER gerekli}"
: "${IYZICO_PASSWORD:?IYZICO_PASSWORD gerekli}"
: "${PANEL_USER:?PANEL_USER gerekli}"
: "${PANEL_PASSWORD:?PANEL_PASSWORD gerekli}"
# Yalnız ad çakışması kontrolü için (cargo kullanıcısını init-cargo-user.sh kurar; şifresi bu betiğe verilmez).
# review_ai adı burada denetlenmez: yorum yapay zekâsı ayarı hiçbir koşulda ödeme kurulumunu durduramaz. Çakışmayı
# init-review-ai-user.sh her şeyden önce denetler ve yalnız kendisi durur; o kullanıcıya hiç dokunmaz.
CARGO_USER="${CARGO_USER:-cargo}"
API="${RABBITMQ_API:-http://rabbitmq:15672/api}"
VHOST="%2F"

fail() { echo "rabbitmq-init-apps: $1" >&2; exit 1; }

# Ad URL yolunda kaçırılmadan kullanılır: yalnız harf, rakam, - ve _ (1-64 karakter).
valid_name() { # $1 değişken adı, $2 değer
  case "$2" in
    ''|*[!A-Za-z0-9_-]*) fail "$1 yalnız harf, rakam, - ve _ içerebilir (1-64 karakter)" ;;
  esac
  [ "${#2}" -le 64 ] || fail "$1 en fazla 64 karakter olabilir"
}
valid_name BACKEND_USER "$BACKEND_USER"
valid_name IYZICO_USER "$IYZICO_USER"
valid_name PANEL_USER "$PANEL_USER"

# Aynı ad iki kez verilirse PUT /users öncekini ezer (ör. yönetici adı verilirse administrator etiketi silinir).
differ() { # $1 ve $2 iki ad
  if [ "$1" = "$2" ]; then
    fail "kullanıcı adları birbirinden ve yönetici/cargo adından farklı olmalı ('$1')"
  fi
}
differ "$BACKEND_USER" "$IYZICO_USER"
differ "$BACKEND_USER" "$PANEL_USER"
differ "$IYZICO_USER" "$PANEL_USER"
for app in "$BACKEND_USER" "$IYZICO_USER" "$PANEL_USER"; do
  differ "$app" "$RABBITMQ_ADMIN_USER"
  differ "$app" "$CARGO_USER"
done

# iyzico şifresi bağlantı adresinin (amqp://kullanıcı:şifre@...) içinde, panel şifresi panel giriş
# betiğinin (autologin.js) dizgesi içinde gider: kaçırma gerektiren karakter kabul edilmez.
case "$IYZICO_PASSWORD" in *[!A-Za-z0-9_-]*) fail "IYZICO_PASSWORD yalnız harf, rakam, - ve _ içerebilir" ;; esac
case "$PANEL_PASSWORD" in *[!A-Za-z0-9_-]*) fail "PANEL_PASSWORD yalnız harf, rakam, - ve _ içerebilir" ;; esac

# JSON / curl yapılandırma dizgesi içinde ters bölü ve çift tırnak kaçırılır.
esc() { printf '%s' "$1" | sed 's/\\/\\\\/g; s/"/\\"/g'; }

# Kimlik bilgisi komut satırında (ps) görünmesin diye curl'e stdin'den yapılandırma olarak verilir.
# Hata mesajına yalnız yöntem, yol ve RabbitMQ'nun yanıtı yazılır (gövde, yani şifre, yazılmaz).
request() { # $1 yöntem, $2 yol, $3 gövde (JSON, boş olabilir); HTTP kodunu $code'a yazar, hiçbir şey yazdırmaz
  printf '%s' "$3" > /tmp/body.json
  code=$(printf 'user = "%s:%s"\n' "$(esc "$RABBITMQ_ADMIN_USER")" "$(esc "$RABBITMQ_ADMIN_PASSWORD")" \
    | curl -sS -K - -o /tmp/resp -w '%{http_code}' -X "$1" -H 'content-type: application/json' \
        --data-binary @/tmp/body.json "$API$2") || code=000
  rm -f /tmp/body.json
}
call() { # request + başarısızsa hata satırı ve 1
  request "$@"
  case "$code" in
    2??) return 0 ;;
    *) echo "rabbitmq-init-apps: $1 $2 -> HTTP $code $(cat /tmp/resp 2>/dev/null || true)" >&2; return 1 ;;
  esac
}
# Nesne var mı (200: evet, 404: hayır, başka yanıt: betik durur). $1 yol
exists() {
  request GET "$1" ""
  case "$code" in
    200) return 0 ;;
    404) return 1 ;;
    *) fail "GET $1 -> HTTP $code $(cat /tmp/resp 2>/dev/null || true)" ;;
  esac
}

exchange() { # $1 ad, $2 tür, $3 argümanlar (JSON nesnesi)
  call PUT "/exchanges/$VHOST/$1" \
    "{\"type\":\"$2\",\"durable\":true,\"auto_delete\":false,\"internal\":false,\"arguments\":$3}"
}
queue() { # $1 ad, $2 argümanlar (JSON nesnesi)
  call PUT "/queues/$VHOST/$1" "{\"durable\":true,\"auto_delete\":false,\"arguments\":$2}"
}
bind() { # $1 exchange, $2 kuyruk, $3 yönlendirme anahtarı (aynı bağ tekrar eklenince değişiklik olmaz)
  call POST "/bindings/$VHOST/e/$1/q/$2" "{\"routing_key\":\"$3\",\"arguments\":{}}"
}

# Olay kuyruğu grubu: ana kuyruk (reddedilen → "" üzerinden Q.dlq), DLQ ve üç bekleme kuyruğu
# (süre dolunca "" üzerinden ana kuyruğa döner). Süreler PaymentEventTopology.RETRY_DELAYS ile aynı.
# init-review-ai-user.sh'deki review_event_queues aynı kalıbın sınırlı (süre/adet/bayt) hâlidir; bekleme süreleri
# değişirse ikisi birlikte. Buradaki kuyruklar sınırsızdır: ödeme ve kargo olayı atılmaz.
event_queues() { # $1 ana kuyruk adı
  queue "$1" "{\"x-dead-letter-exchange\":\"\",\"x-dead-letter-routing-key\":\"$1.dlq\"}"
  queue "$1.dlq" '{}'
  n=1
  for ttl in 5000 30000 120000; do
    queue "$1.retry.$n" \
      "{\"x-message-ttl\":$ttl,\"x-dead-letter-exchange\":\"\",\"x-dead-letter-routing-key\":\"$1\"}"
    n=$((n + 1))
  done
}

# Sağlık kontrolü (ping) yönetim eklentisinden önce yeşile dönebilir; API hazır olana kadar beklenir.
i=0
until call GET /whoami ""; do
  i=$((i + 1))
  [ "$i" -ge 60 ] && fail "yönetim API'sine ulaşılamadı"
  sleep 2
done

# 1) exchange'ler (AE önce: "payments" onu gösterir)
exchange payments.unrouted fanout '{}'
exchange payments topic '{"alternate-exchange":"payments.unrouted"}'

# 2) kuyruklar
queue payments.unrouted '{}'
queue iyzico.charge-requests '{}'
event_queues backend.payment-events
event_queues backend.shipment-events

# 3) bağlar
bind payments.unrouted payments.unrouted ''
bind payments iyzico.charge-requests commands.payment.charge
bind payments backend.payment-events 'payment.#'
bind cargo backend.shipment-events 'shipment.#'

# 4) kullanıcılar (şifre değiştiyse güncellenir), izinler, konu izinleri
call PUT "/users/$BACKEND_USER" "{\"password\":\"$(esc "$BACKEND_PASSWORD")\",\"tags\":\"\"}"
call PUT "/users/$IYZICO_USER" "{\"password\":\"$(esc "$IYZICO_PASSWORD")\",\"tags\":\"\"}"
call PUT "/users/$PANEL_USER" "{\"password\":\"$(esc "$PANEL_PASSWORD")\",\"tags\":\"monitoring\"}"

call PUT "/permissions/$VHOST/$BACKEND_USER" \
  '{"configure":"^$","write":"^(amq\\.default|payments|cargo|reviews)$","read":"^backend\\.((payment|shipment|review-ai)-events(\\.dlq|\\.retry\\.[1-3])?|review-ai-status)$"}'
call PUT "/permissions/$VHOST/$IYZICO_USER" \
  '{"configure":"^$","write":"^payments$","read":"^iyzico\\.charge-requests$"}'
call PUT "/permissions/$VHOST/$PANEL_USER" \
  '{"configure":"^$","write":"^$","read":"^$"}'

call PUT "/topic-permissions/$VHOST/$BACKEND_USER" \
  '{"exchange":"payments","write":"^commands\\.payment\\.charge$","read":"^$"}'
call PUT "/topic-permissions/$VHOST/$BACKEND_USER" \
  '{"exchange":"cargo","write":"^commands\\.shipment\\.create$","read":"^$"}'
call PUT "/topic-permissions/$VHOST/$IYZICO_USER" \
  '{"exchange":"payments","write":"^payment\\.[a-z_]+$","read":"^$"}'

# backend'in "reviews" konu izni: RabbitMQ konu iznini yalnız var olan exchange için kaydeder (yoksa 400
# no_such_exchange). "reviews"u init-review-ai-user.sh kurar ve bu betikle sırasız çalışır; o betik de
# "reviews"u kurduktan hemen sonra, backend kullanıcısı varsa aynı kaydı yazar. Bu betik kullanıcıları yukarıda
# kurduğu, o betik exchange'i kaydı yazmadan önce kurduğu için, ikisi de başarıyla bittiğinde (sıra ne olursa
# olsun) kayıt mutlaka vardır. Exchange yoksa burada atlanır: yorum kurulumu düşse de ödeme kurulumu sürer.
if exists "/exchanges/$VHOST/reviews"; then
  call PUT "/topic-permissions/$VHOST/$BACKEND_USER" \
    '{"exchange":"reviews","write":"^commands\\.(review-summary\\.generate|review-analysis\\.analyze|review-topics\\.discover|review-ai\\.power|product-type\\.classify|question\\.check)$","read":"^$"}'
else
  echo "rabbitmq-init-apps: reviews exchange'i yok; backend'in reviews konu iznini init-review-ai-user.sh yazar"
fi

echo "rabbitmq-init-apps: uygulama kullanicilari ve izinleri hazir"
