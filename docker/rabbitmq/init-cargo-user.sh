#!/bin/sh
# Kargo tarafının ORTAK RabbitMQ topolojisini ve cargo-service kullanıcısını kurar (her "up"ta çalışır,
# tekrar çalıştırılabilir). Yönetim HTTP API'si yönetici kullanıcıyla (RABBITMQ_ADMIN_USER) kullanılır;
# yöneticiye dokunulmaz. compose'da init-app-users.sh'den ÖNCE çalışır (o betik "cargo" exchange'ine bağ kurar).
#
# Topolojinin sahibi bu betiklerdir: servisler (backend, cargo-service) yalnız pasif kontrol yapar, hiçbir
# şey tanımlamaz. Yalnız PUT/POST kullanılır; SİLME (DELETE) ve BOŞALTMA (purge) YOKTUR. Var olan bir kuyruk
# ya da exchange farklı ayarlarla duruyorsa RabbitMQ 406 döner, betik durur ve servisler başlamaz (veri
# kaybı yerine durma). Ayarlar eski koddaki tanımlarla (CargoTopology.cs / CargoTopology.java, a9da521)
# birebir aynıdır; canlı hacimde bu ayarlarla duran nesneler olduğu gibi kalır.
#
# Topoloji (vhost "/"):
#   exchange cargo.unrouted              fanout
#   queue    cargo.unrouted              argümansız; cargo.unrouted'a "" ile bağlı
#   exchange cargo                       topic, alternate-exchange = cargo.unrouted
#   exchange cargo.dlx                   direct
#   exchange cargo.retry                 direct
#   queue    cargo.shipment-requests.dlq argümansız; cargo.dlx'e "cargo.shipment-requests.dlq" ile bağlı
#   queue    cargo.shipment-requests     x-dead-letter-exchange=cargo.dlx,
#                                        x-dead-letter-routing-key=cargo.shipment-requests.dlq;
#                                        cargo'ya "commands.shipment.create", cargo.retry'a "cargo.shipment-requests" ile bağlı
#
# cargo kullanıcısının izinleri (etiket yok, yalnız AMQP; https://www.rabbitmq.com/docs/access-control):
#   configure  ^$                          → hiçbir şey tanımlayamaz, silemez, bağlayamaz
#   write      cargo                       → olay yayını (konu izniyle yalnız shipment.*)
#              cargo.retry                 → tanınmayan hatada komutun sayaçlı kopyasının yeniden yayını
#   read       cargo.shipment-requests     → komut tüketimi
#   Reddedilen komutu DLQ'ya broker taşır; cargo'nun cargo.dlx'te izni gerekmez.
#   Varsayılan exchange (amq.default) YOK: direct exchange'de konu izni çalışmadığından "" üzerindeki yazma
#   izni her kuyruğa (ör. iyzico.charge-requests) mesaj bırakmaya izin verirdi.
#   topic (cargo exchange'i)  write ^shipment\.  read ^$ → "commands.shipment.create" YAYINLAYAMAZ, bağ kuramaz
set -eu

: "${RABBITMQ_ADMIN_USER:?RABBITMQ_ADMIN_USER gerekli}"
: "${RABBITMQ_ADMIN_PASSWORD:?RABBITMQ_ADMIN_PASSWORD gerekli}"
: "${CARGO_USER:?CARGO_USER gerekli}"
: "${CARGO_PASSWORD:?CARGO_PASSWORD gerekli}"
API="${RABBITMQ_API:-http://rabbitmq:15672/api}"
VHOST="%2F"

fail() { echo "rabbitmq-init: $1" >&2; exit 1; }

# Ad URL yolunda kaçırılmadan kullanılır: yalnız harf, rakam, - ve _ (1-64 karakter).
valid_name() { # $1 değişken adı, $2 değer
  case "$2" in
    ''|*[!A-Za-z0-9_-]*) fail "$1 yalnız harf, rakam, - ve _ içerebilir (1-64 karakter)" ;;
  esac
  [ "${#2}" -le 64 ] || fail "$1 en fazla 64 karakter olabilir"
}
valid_name CARGO_USER "$CARGO_USER"
# Aynı ad verilirse PUT /users yöneticiyi ezer ve administrator etiketini siler.
if [ "$CARGO_USER" = "$RABBITMQ_ADMIN_USER" ]; then
  fail "CARGO_USER yönetici adından farklı olmalı"
fi

# JSON / curl yapılandırma dizgesi içinde ters bölü ve çift tırnak kaçırılır.
esc() { printf '%s' "$1" | sed 's/\\/\\\\/g; s/"/\\"/g'; }

# Kimlik bilgisi komut satırında (ps) görünmesin diye curl'e stdin'den yapılandırma olarak verilir.
# Hata mesajına yalnız yöntem, yol ve RabbitMQ'nun yanıtı yazılır (gövde, yani şifre, yazılmaz).
call() { # $1 yöntem, $2 yol, $3 gövde (JSON, boş olabilir)
  printf '%s' "$3" > /tmp/body.json
  code=$(printf 'user = "%s:%s"\n' "$(esc "$RABBITMQ_ADMIN_USER")" "$(esc "$RABBITMQ_ADMIN_PASSWORD")" \
    | curl -sS -K - -o /tmp/resp -w '%{http_code}' -X "$1" -H 'content-type: application/json' \
        --data-binary @/tmp/body.json "$API$2") || code=000
  rm -f /tmp/body.json
  case "$code" in
    2??) return 0 ;;
    *) echo "rabbitmq-init: $1 $2 -> HTTP $code $(cat /tmp/resp 2>/dev/null || true)" >&2; return 1 ;;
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

# Sağlık kontrolü (ping) yönetim eklentisinden önce yeşile dönebilir; API hazır olana kadar beklenir.
i=0
until call GET /whoami ""; do
  i=$((i + 1))
  [ "$i" -ge 60 ] && fail "yönetim API'sine ulaşılamadı"
  sleep 2
done

# 1) exchange'ler (AE önce: "cargo" onu gösterir)
exchange cargo.unrouted fanout '{}'
exchange cargo topic '{"alternate-exchange":"cargo.unrouted"}'
exchange cargo.dlx direct '{}'
exchange cargo.retry direct '{}'

# 2) kuyruklar
queue cargo.unrouted '{}'
queue cargo.shipment-requests.dlq '{}'
queue cargo.shipment-requests \
  '{"x-dead-letter-exchange":"cargo.dlx","x-dead-letter-routing-key":"cargo.shipment-requests.dlq"}'

# 3) bağlar
bind cargo.unrouted cargo.unrouted ''
bind cargo.dlx cargo.shipment-requests.dlq cargo.shipment-requests.dlq
bind cargo cargo.shipment-requests commands.shipment.create
bind cargo.retry cargo.shipment-requests cargo.shipment-requests

# 4) kullanıcı, izinler, konu izinleri (şifre değiştiyse güncellenir)
call PUT "/users/$CARGO_USER" "{\"password\":\"$(esc "$CARGO_PASSWORD")\",\"tags\":\"\"}"
call PUT "/permissions/$VHOST/$CARGO_USER" \
  '{"configure":"^$","write":"^(cargo|cargo\\.retry)$","read":"^cargo\\.shipment-requests$"}'
call PUT "/topic-permissions/$VHOST/$CARGO_USER" \
  '{"exchange":"cargo","write":"^shipment\\.","read":"^$"}'

echo "rabbitmq-init: '$CARGO_USER' kullanıcısı, kargo topolojisi ve izinleri hazır"
