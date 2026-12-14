# E-ticaret sistemini tek tıkla başlatır: Docker Desktop -> tüm konteynerler -> ngrok -> tarayıcı.
# Masaüstündeki "E-ticaret Başlat" kısayolu bu dosyayı çalıştırır. Tekrar çalıştırmak güvenlidir:
# zaten çalışan şeylere dokunmaz.

# "Stop" kullanılmaz: Windows PowerShell 5.1'de docker'ın hata çıktısına yazdığı her satır (Docker kapalıyken
# "failed to connect", compose'un ilerleme satırları) betiği durdururdu. Başarı her adımda $LASTEXITCODE ile denetlenir.
$ErrorActionPreference = "Continue"
$Project = $PSScriptRoot
$DockerExe = Join-Path $env:LOCALAPPDATA "Programs\DockerDesktop\Docker Desktop.exe"
$NgrokUrl = "https://rescuer-premises-program.ngrok-free.dev"
$Host.UI.RawUI.WindowTitle = "E-ticaret başlatılıyor"

function Step($text) { Write-Host ""; Write-Host "==> $text" -ForegroundColor Cyan }
function Ok($text) { Write-Host "    $text" -ForegroundColor Green }
function Fail($text) {
    Write-Host "    $text" -ForegroundColor Red
    Read-Host "Kapatmak için Enter'a basın"
    exit 1
}

function DockerReady {
    docker info --format "{{.ServerVersion}}" 2>&1 | Out-Null
    return $LASTEXITCODE -eq 0
}

# 1) Docker Desktop
Step "Docker Desktop"
if (DockerReady) {
    Ok "Zaten çalışıyor."
} else {
    if (-not (Test-Path $DockerExe)) { Fail "Docker Desktop bulunamadı: $DockerExe" }
    # Docker düzgün kapanmazsa (bilgisayar kapatıldı vb.) eski "engine.sock" kalır; Windows bu dosyayı
    # silmeye/taşımaya izin vermediği için Docker açılırken çöker. Docker kapalıyken klasörü kenara alırız,
    # Docker açılınca yenisini oluşturur.
    $secrets = Join-Path $env:LOCALAPPDATA "docker-secrets-engine"
    if (-not (Get-Process "Docker Desktop" -ErrorAction SilentlyContinue) -and (Test-Path (Join-Path $secrets "engine.sock"))) {
        Rename-Item -LiteralPath $secrets -NewName ("docker-secrets-engine.eski-" + (Get-Date -Format "yyyyMMdd-HHmmss")) -ErrorAction SilentlyContinue
        Write-Host "    Docker'dan kalan eski bağlantı dosyası kenara alındı."
    }
    Start-Process $DockerExe
    Write-Host "    Başlatıldı, hazır olması bekleniyor (1-2 dk sürebilir)..."
    $deadline = (Get-Date).AddMinutes(4)
    while (-not (DockerReady)) {
        if ((Get-Date) -gt $deadline) { Fail "Docker 4 dakikada hazır olmadı." }
        Start-Sleep -Seconds 3
    }
    Ok "Hazır."
}

# 2) Konteynerler (postgres, rabbitmq, iyzico-service, backend, frontend, pgadmin, grafana)
Step "Konteynerler başlatılıyor"
Set-Location $Project
# Önce imajlar güncel koddan derlenir (değişmeyenler önbellekten saniyeler içinde geçer). Derleme düşerse
# eski imajla açılmaz: eski backend ile yeni iyzico-service birlikte çalışırsa ödeme olayları kaybolabilir.
Write-Host "    İmajlar derleniyor (kod değiştiyse birkaç dakika sürebilir)..."
docker compose build
if ($LASTEXITCODE -ne 0) { Fail "İmaj derlemesi başarısız; eski imajla başlatılmadı. İnternet bağlantısını kontrol edip tekrar deneyin." }
docker compose up -d
if ($LASTEXITCODE -ne 0) { Fail "docker compose up başarısız." }

Write-Host "    Backend'in hazır olması bekleniyor..."
$deadline = (Get-Date).AddMinutes(3)
while ($true) {
    $state = docker compose ps backend --format "{{.Status}}" 2>$null
    if ($state -match "healthy" -and $state -notmatch "unhealthy") { break }
    if ((Get-Date) -gt $deadline) { Fail "Backend 3 dakikada hazır olmadı. Durum: $state" }
    Start-Sleep -Seconds 3
}
Ok "Backend hazır."

# 3) ngrok (iyzico'nun 3D Secure dönüşü için dışarıdan erişim)
Step "ngrok"
if (Get-Process ngrok -ErrorAction SilentlyContinue) {
    Ok "Zaten çalışıyor."
} else {
    Start-Process powershell -ArgumentList '-NoExit', '-Command', "ngrok http --url=$NgrokUrl 8080"
    Ok "Ayrı pencerede başlatıldı: $NgrokUrl"
}

# 4) Durum ve tarayıcı
Step "Durum"
docker compose ps --format "table {{.Service}}`t{{.Status}}"

Write-Host ""
Write-Host "Mağaza / admin paneli : http://localhost:3000"
Write-Host "Backend (Swagger)     : http://localhost:8080/swagger-ui.html"
Write-Host "Grafana               : http://localhost:3001"
Write-Host "pgAdmin               : http://localhost:5050 (giriş gerekmez)"
Write-Host "RabbitMQ paneli       : http://localhost:15672 (otomatik giriş: salt okunur panel kullanıcısı; yönetici girişi elle)"
Write-Host "ngrok                 : $NgrokUrl"

# Paneller giriş yapılmış açılır: Grafana ve pgAdmin girişsiz, RabbitMQ autologin sayfasıyla salt okunur
# panel kullanıcısına (kuyruklar ve sayılar görünür; mesaj okuma/yayın yok). Yönetici girişi elle yapılır.
Start-Process "http://localhost:3000"
Start-Process "http://localhost:15672/autologin.html"
Start-Process "http://localhost:3001"
Start-Process "http://localhost:5050"

# 5) Yorum yapay zekâsı: uykuda başlar, yönetici panelindeki "Aç" butonuyla çalışır. Bilerek ngrok'tan sonradır:
# derlemesi uzun sürse ya da takılsa bile site ve 3D Secure dönüşü çalışır. Kurulamazsa site onsuz açılır.
Step "Yorum yapay zekâsı"
docker compose --profile ai up -d --build review-ai-service
if ($LASTEXITCODE -ne 0) { Write-Host "    UYARI: yorum yapay zekâsı başlatılamadı; site onsuz çalışır." -ForegroundColor Yellow }

Write-Host ""
Ok "Her şey çalışıyor. Bu pencere 10 saniye sonra kapanacak."
Start-Sleep -Seconds 10
