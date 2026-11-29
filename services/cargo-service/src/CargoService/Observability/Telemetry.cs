using System.Diagnostics;
using CargoService.Shipping;
using OpenTelemetry;
using OpenTelemetry.Metrics;
using OpenTelemetry.Resources;
using OpenTelemetry.Trace;

namespace CargoService.Observability;

/// <summary>
/// OpenTelemetry: izler, ölçümler ve loglar OTLP ile dışarı aktarılır (yerelde compose'daki lgtm/Grafana).
/// Standart ortam değişkenleriyle yapılandırılır: <c>OTEL_EXPORTER_OTLP_ENDPOINT</c> boşsa hiçbir şey
/// kaydedilmez (testler ve yerel çalıştırma etkilenmez); <c>OTEL_EXPORTER_OTLP_PROTOCOL</c> ve diğer
/// <c>OTEL_*</c> ayarlarını OTLP aktarıcısı kendisi okur. Servis adı <c>OTEL_SERVICE_NAME</c>, boşsa
/// <c>cargo-service</c>.
/// </summary>
public static class Telemetry
{
    public const string EndpointKey = "OTEL_EXPORTER_OTLP_ENDPOINT";
    public const string ServiceNameKey = "OTEL_SERVICE_NAME";
    public const string DefaultServiceName = "cargo-service";

    /// <summary>Npgsql'in kendi izleme ve ölçüm kaynağının adı (ActivitySource ve Meter).</summary>
    public const string NpgsqlSource = "Npgsql";

    /// <summary>İzlenmeyen sağlık uçlarının ortak öneki (/health/live, /health/ready).</summary>
    public const string HealthPathPrefix = "/health";

    public static void Register(IServiceCollection services, IConfiguration configuration)
    {
        if (string.IsNullOrWhiteSpace(configuration[EndpointKey]))
        {
            return;
        }

        var serviceName = configuration[ServiceNameKey] is { Length: > 0 } name ? name : DefaultServiceName;
        services.AddOpenTelemetry()
            .ConfigureResource(resource => resource.AddService(serviceName))
            .WithTracing(tracing => tracing
                // Sağlık yoklamaları (Docker her birkaç saniyede bir) iz üretmez; ölçümlerde yine sayılır.
                .AddAspNetCoreInstrumentation(options => options.Filter = context =>
                    !context.Request.Path.StartsWithSegments(HealthPathPrefix))
                .AddHttpClientInstrumentation()
                .AddSource(NpgsqlSource)
                .AddProcessor(new DropFailedDbSpans()))
            .WithMetrics(metrics => metrics
                .AddAspNetCoreInstrumentation()
                .AddHttpClientInstrumentation()
                .AddRuntimeInstrumentation()
                .AddMeter(NpgsqlSource)
                .AddMeter(ShipmentReconciler.MeterName))
            // Loglar mevcut ILogger filtreleriyle aynı satırlardır; yalnızca ek bir hedefe yazılır.
            .WithLogging()
            // Aktarıcı her hattın son işlemcisi olarak eklenir; DropFailedDbSpans ondan önce çalışır.
            .UseOtlpExporter();
    }

    /// <summary>
    /// Hatayla biten Npgsql span'lerini dışarı göndermez: Npgsql istisnayı span'e olay olarak ekler ve
    /// Postgres hata metni ile istisnanın ToString'i değer taşıyabilir (alıcı adı, telefon, adres). Hata
    /// yine çağıranda loglanır (yalnızca tip ve SqlState) ve Npgsql ölçümlerinde error.type ile sayılır.
    /// </summary>
    private sealed class DropFailedDbSpans : BaseProcessor<Activity>
    {
        public override void OnEnd(Activity activity)
        {
            if (activity.Source.Name == NpgsqlSource
                && (activity.Status == ActivityStatusCode.Error || activity.Events.Any(e => e.Name == "exception")))
            {
                activity.ActivityTraceFlags &= ~ActivityTraceFlags.Recorded;
            }
        }
    }
}
