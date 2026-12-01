#!/bin/sh
# Yorum yapay zekâsı tarafının ORTAK RabbitMQ topolojisini ve review-ai-service kullanıcısını kurar (her "up"ta
# çalışır, tekrar çalıştırılabilir). Yönetim HTTP API'si yönetici kullanıcıyla (RABBITMQ_ADMIN_USER) kullanılır;
# yöneticiye ve diğer servis kullanıcılarına dokunulmaz; tek istisna backend'in "reviews" konu izni (aşağıda).
#
# Bağımsızdır: diğer betiklerin kurduğu hiçbir nesneye dayanmaz, diğer betikler de bunun kurduklarına dayanmaz.
# compose'da init-cargo-user.sh ve init-app-users.sh ile sırasız (aynı anda olabilir) çalışır ve onlar bunu
# beklemez. Bu betik düşerse yalnız yorum yapay zekâsı nesneleri (aşağıdaki tablo) ve review_ai kullanıcısı
# eksik kalır, review-ai-service başlamaz; ödeme, kargo ve backend kurulumu ve açılışı etkilenmez.
# Backend'in bu nesnelerdeki vhost iznini (reviews'a yazma, backend.review-ai-events okuma) init-app-users.sh
# yazar; vhost izni nesnenin var olmasını gerektirmez. backend'in "reviews" konu izni (yalnız
# commands.review-summary.generate) ise yalnız exchange varken kaydedilebildiği için iki betikte de yazılır:
# burada "reviews" kurulur kurulmaz (backend kullanıcısı varsa), init-app-users.sh'de ("reviews" varsa).
# Sıra ne olursa olsun ikisi de başarıyla bitince kayıt vardır; değer iki yerde aynıdır.
#
# Topolojinin sahibi bu betiklerdir: servisler (backend, review-ai-service) yalnız pasif kontrol yapar, hiçbir
# şey tanımlamaz. Yalnız PUT/POST kullanılır; SİLME (DELETE) ve BOŞALTMA (purge) YOKTUR. Var olan bir kuyruk
# ya da exchange farklı ayarlarla duruyorsa RabbitMQ 406 döner ve betik durur (veri kaybı yerine durma);
# yalnız review-ai-service başlamaz.
#
# Topoloji (vhost "/"; sözleşme: services/review-ai-service/README.md):
#   exchange reviews.unrouted                  fanout
#   queue    reviews.unrouted                  argümansız; reviews.unrouted'a "" ile bağlı
#   exchange reviews                           topic, alternate-exchange = reviews.unrouted
#   exchange reviews.dlx                       direct
#   queue    review-ai.summary-requests.dlq    argümansız; reviews.dlx'e "review-ai.summary-requests.dlq" ile bağlı
#   queue    review-ai.summary-requests        x-dead-letter-exchange=reviews.dlx,
#                                              x-dead-letter-routing-key=review-ai.summary-requests.dlq;
#                                              reviews'a "commands.review-summary.generate" ile bağlı
#   backend'in olay kuyruğu grubu (Q = backend.review-ai-events; init-app-users.sh'deki backend.payment-events
#   ve backend.shipment-events ile aynı kalıp ve süreler):
#   queue    Q                                 x-dead-letter-exchange="", x-dead-letter-routing-key=Q.dlq;
#                                              reviews'a "review.summary.#" ile bağlı
#   queue    Q.dlq                             argümansız
#   queue    Q.retry.1 / .2 / .3               x-message-ttl 5000 / 30000 / 120000 (tamsayı),
#                                              x-dead-letter-exchange="", x-dead-letter-routing-key=Q
#
# review_ai kullanıcısının izinleri (etiket yok, yalnız AMQP; https://www.rabbitmq.com/docs/access-control):
#   configure  ^$                          → hiçbir şey tanımlayamaz, silemez, bağlayamaz
#   write      reviews                     → özet sonucu yayını (konu izniyle yalnız review.summary.generated/failed)
#   read       review-ai.summary-requests  → komut tüketimi ve açılıştaki pasif kontrol
#   Reddedilen (reject, requeue=false) komutu DLQ'ya broker taşır; review_ai'nin reviews.dlx'te izni gerekmez.
#   Varsayılan exchange (amq.default) YOK: direct exchange'de konu izni çalışmadığından "" üzerindeki yazma
#   izni her kuyruğa (ör. iyzico.charge-requests) mesaj bırakmaya izin verirdi.
#   topic (reviews exchange'i)  write ^review\.summary\.(generated|failed)$  read ^$
#     → "commands.review-summary.generate" YAYINLAYAMAZ, başka olay türü uyduramaz.
#   Şifre bağlantı adresinin (amqp://kullanıcı:şifre@...) içinde gider: yalnız harf, rakam, - ve _.
set -eu

: "${RABBITMQ_ADMIN_USER:?RABBITMQ_ADMIN_USER gerekli}"
: "${RABBITMQ_ADMIN_PASSWORD:?RABBITMQ_ADMIN_PASSWORD gerekli}"
: "${REVIEW_AI_USER:?REVIEW_AI_USER gerekli}"
: "${REVIEW_AI_PASSWORD:?REVIEW_AI_PASSWORD gerekli}"
# Yalnız ad çakışması kontrolü için (bu kullanıcıları diğer betikler kurar; şifreleri buraya verilmez).
CARGO_USER="${CARGO_USER:-cargo}"
BACKEND_USER="${BACKEND_USER:-backend}"
IYZICO_USER="${IYZICO_USER:-iyzico}"
PANEL_USER="${PANEL_USER:-panel}"
API="${RABBITMQ_API:-http://rabbitmq:15672/api}"
VHOST="%2F"

fail() { echo "rabbitmq-init-review-ai: $1" >&2; exit 1; }

# Ad URL yolunda kaçırılmadan kullanılır: yalnız harf, rakam, - ve _ (1-64 karakter).
valid_name() { # $1 değişken adı, $2 değer
  case "$2" in
    ''|*[!A-Za-z0-9_-]*) fail "$1 yalnız harf, rakam, - ve _ içerebilir (1-64 karakter)" ;;
  esac
  [ "${#2}" -le 64 ] || fail "$1 en fazla 64 karakter olabilir"
}
valid_name REVIEW_AI_USER "$REVIEW_AI_USER"
valid_name BACKEND_USER "$BACKEND_USER" # backend'in konu izni yolunda kullanılır
# Aynı ad verilirse PUT /users o kullanıcıyı ezer (yönetici adı verilirse administrator etiketi silinir,
# backend adı verilirse backend'in şifresi değişir). Kontrol her şeyden önce yapılır.
for other in "$RABBITMQ_ADMIN_USER" "$CARGO_USER" "$BACKEND_USER" "$IYZICO_USER" "$PANEL_USER"; do
  if [ "$REVIEW_AI_USER" = "$other" ]; then
    fail "REVIEW_AI_USER yönetici ve diğer servis kullanıcılarının adından farklı olmalı"
  fi
done
case "$REVIEW_AI_PASSWORD" in *[!A-Za-z0-9_-]*) fail "REVIEW_AI_PASSWORD yalnız harf, rakam, - ve _ içerebilir" ;; esac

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
    *) echo "rabbitmq-init-review-ai: $1 $2 -> HTTP $code $(cat /tmp/resp 2>/dev/null || true)" >&2; return 1 ;;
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

# Olay kuyruğu grubu: init-app-users.sh'deki event_queues ile birebir aynı (ayar farkı 406 verirdi).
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

# 1) exchange'ler (AE önce: "reviews" onu gösterir)
exchange reviews.unrouted fanout '{}'
exchange reviews topic '{"alternate-exchange":"reviews.unrouted"}'
# backend'in "reviews" konu izni, exchange kurulur kurulmaz (backend vhost izniyle "reviews"a yazabilir; konu izni
# kaydı yokken her anahtara yazabilirdi). RabbitMQ bu kaydı yalnız var olan kullanıcı ve exchange için tutar.
# Kullanıcıyı init-app-users.sh kurar ve bu betikle sırasız çalışır: kullanıcı henüz yoksa burada atlanır, o
# betik kullanıcıyı kurduktan sonra exchange'i görüp aynı kaydı yazar (bkz. init-app-users.sh'nin sonu).
if exists "/users/$BACKEND_USER"; then
  call PUT "/topic-permissions/$VHOST/$BACKEND_USER" \
    '{"exchange":"reviews","write":"^commands\\.review-summary\\.generate$","read":"^$"}'
else
  echo "rabbitmq-init-review-ai: $BACKEND_USER kullanicisi yok; reviews konu iznini init-app-users.sh yazar"
fi
exchange reviews.dlx direct '{}'

# 2) kuyruklar
queue reviews.unrouted '{}'
queue review-ai.summary-requests.dlq '{}'
queue review-ai.summary-requests \
  '{"x-dead-letter-exchange":"reviews.dlx","x-dead-letter-routing-key":"review-ai.summary-requests.dlq"}'
event_queues backend.review-ai-events

# 3) bağlar
bind reviews.unrouted reviews.unrouted ''
bind reviews.dlx review-ai.summary-requests.dlq review-ai.summary-requests.dlq
bind reviews review-ai.summary-requests commands.review-summary.generate
bind reviews backend.review-ai-events 'review.summary.#'

# 4) kullanıcı, izinler, konu izni (şifre değiştiyse güncellenir)
call PUT "/users/$REVIEW_AI_USER" "{\"password\":\"$(esc "$REVIEW_AI_PASSWORD")\",\"tags\":\"\"}"
call PUT "/permissions/$VHOST/$REVIEW_AI_USER" \
  '{"configure":"^$","write":"^reviews$","read":"^review-ai\\.summary-requests$"}'
call PUT "/topic-permissions/$VHOST/$REVIEW_AI_USER" \
  '{"exchange":"reviews","write":"^review\\.summary\\.(generated|failed)$","read":"^$"}'

echo "rabbitmq-init-review-ai: yorum yapay zeka kullanicisi, topolojisi ve izinleri hazir"
