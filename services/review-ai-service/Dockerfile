# Yorum özeti yapay zekâ servisi (Python 3.12, yalnız CPU). Kodu insan yazar: app/ paketi ve requirements.txt
# bu klasörde olmadan imaj kurulmaz (compose'da "ai" profilinde olduğu için varsayılan "up" kurmaz).
# Beklenen yapı ve sözleşme: README.md.
FROM python:3.12-slim

# .pyc yazılmaz, loglar tamponlanmadan akar; pip önbelleği imaja girmez.
ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1 \
    PIP_NO_CACHE_DIR=1 \
    PIP_DISABLE_PIP_VERSION_CHECK=1

WORKDIR /app

# Root olmayan kullanıcı. /models adlı birimin bağlandığı yer: Docker yeni birimi ilk bağlarken bu klasörün
# sahibini kopyalar, böylece servis modeli birime yazabilir.
RUN groupadd --system --gid 10001 app \
    && useradd --system --uid 10001 --gid app --home-dir /app --no-create-home --shell /usr/sbin/nologin app \
    && mkdir -p /models \
    && chown app:app /models

# Bağımlılıklar önce: kod değişince bu katman yeniden kurulmaz. CPU'ya özel paketler (ör. torch'un CPU sürümü)
# requirements.txt içinde "--extra-index-url https://download.pytorch.org/whl/cpu" satırıyla seçilir.
COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt

# Yalnız çalışma zamanı kodu ve sözleşme şemaları (gelen mesajı doğrulamak için). training/ imaja girmez.
COPY app ./app
COPY contract ./contract

USER app
EXPOSE 8083

# ready: bekçi sürecin RabbitMQ bağlantısı açık (yapay zekâ kapalıyken de sağlıklıdır). slim imajda curl/wget yok; python ile sorulur.
HEALTHCHECK --interval=10s --timeout=5s --start-period=120s --retries=6 \
    CMD ["python", "-c", "import urllib.request;urllib.request.urlopen('http://localhost:8083/health/ready', timeout=4)"]

# exec biçimi: SIGTERM doğrudan Python sürecine gider (servis elindeki mesajı bitirip kapanır).
# app.power bekçidir: uykuda başlar, yapay zekâyı (app.main) yönetici panelindeki butona göre açıp kapatır.
CMD ["python", "-m", "app.power"]
