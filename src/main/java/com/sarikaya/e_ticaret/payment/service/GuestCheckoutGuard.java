package com.sarikaya.e_ticaret.payment.service;

import com.sarikaya.e_ticaret.exception.TooManyRequestsException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Locale;

/**
 * Misafir ödemesinde kötüye kullanım sınırı ("Orta" koruma):
 * <ul>
 *   <li>Saatlik deneme sınırı, IP ve e-posta başına ({@link #recordAttempt}). Deneme kendi işleminde
 *       yazılır; kart reddedilip sipariş geri alınsa da sayılır (çalıntı kart denemelerine karşı).</li>
 *   <li>Aynı anda ödemesi bekleyen en çok 1 misafir siparişi, IP ve e-posta başına ({@link #lock}, {@link #requireNoPending}).
 *       Kontrol, sipariş işleminin içinde PostgreSQL danışma kilidiyle yapılır; aynı anda gelen iki istek
 *       ikisi birden geçemez.</li>
 * </ul>
 * Süresi dolan rezervasyon zaten stoğu bırakır; bu sınırlar stoğun misafirlerce kilitlenmesini zorlaştırır.
 */
@Component
public class GuestCheckoutGuard {
    private final NamedParameterJdbcTemplate jdbc;
    private final TransactionTemplate ownTransaction;
    private final int maxAttemptsPerIp;
    private final int maxAttemptsPerEmail;

    public GuestCheckoutGuard(
            NamedParameterJdbcTemplate jdbc,
            PlatformTransactionManager transactionManager,
            @Value("${guest.checkout.max-attempts-per-ip-hour:10}") int maxAttemptsPerIp,
            @Value("${guest.checkout.max-attempts-per-email-hour:5}") int maxAttemptsPerEmail) {
        this.jdbc = jdbc;
        this.ownTransaction = new TransactionTemplate(transactionManager);
        this.ownTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.maxAttemptsPerIp = maxAttemptsPerIp;
        this.maxAttemptsPerEmail = maxAttemptsPerEmail;
    }

    /** E-postayı karşılaştırma için tek biçime getirir (boşluksuz, küçük harf). */
    public static String normalizeEmail(String email) {
        return email.trim().toLowerCase(Locale.ROOT);
    }

    /** IP sütunu 45 karakter; daha uzun (ör. bölge ekli IPv6) adres kısaltılır. */
    public static String normalizeIp(String ip) {
        String value = ip == null || ip.isBlank() ? "unknown" : ip.trim();
        return value.length() > 45 ? value.substring(0, 45) : value;
    }

    /**
     * Denemeyi kaydeder; son bir saatteki deneme sayısı sınırı aşıyorsa reddeder. Ayrı işlemde çalışır ve
     * hemen kaydedilir: çağıranın işlemi geri alınsa da deneme sayılmış kalır. Reddedilen deneme de sayılır.
     */
    public void recordAttempt(String ip, String email) {
        String normalizedIp = normalizeIp(ip);
        String normalizedEmail = normalizeEmail(email);
        Boolean allowed = ownTransaction.execute(status -> {
            MapSqlParameterSource params = new MapSqlParameterSource()
                    .addValue("ip", normalizedIp)
                    .addValue("email", normalizedEmail);
            jdbc.update("DELETE FROM guest_checkout_attempts WHERE created_at < now() - interval '1 day'", params);
            jdbc.update("INSERT INTO guest_checkout_attempts (ip, email) VALUES (:ip, :email)", params);
            Integer byIp = jdbc.queryForObject("""
                    SELECT count(*) FROM guest_checkout_attempts
                     WHERE ip = :ip AND created_at > now() - interval '1 hour'""", params, Integer.class);
            Integer byEmail = jdbc.queryForObject("""
                    SELECT count(*) FROM guest_checkout_attempts
                     WHERE email = :email AND created_at > now() - interval '1 hour'""", params, Integer.class);
            return byIp != null && byIp <= maxAttemptsPerIp && byEmail != null && byEmail <= maxAttemptsPerEmail;
        });
        if (!Boolean.TRUE.equals(allowed)) {
            throw new TooManyRequestsException(
                    "Çok fazla ödeme denemesi yapıldı. Lütfen bir saat sonra tekrar deneyin veya üye olarak alışveriş yapın.");
        }
    }

    /**
     * Çağıranın işleminde çalışır: IP ve e-posta için danışma kilidi alır (işlem bitene kadar tutulur).
     * Aynı IP'den ya da aynı e-postayla gelen misafir istekleri böylece sırayla işlenir.
     */
    public void lock(String ip, String email) {
        // Kilitler her zaman aynı sırayla alınır (deadlock olmasın).
        for (String key : List.of("guest-ip:" + normalizeIp(ip), "guest-email:" + normalizeEmail(email)).stream().sorted().toList()) {
            jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(:key, 0))",
                    new MapSqlParameterSource("key", key), rs -> null);
        }
    }

    /** {@link #lock} sonrası: o IP'den ya da o e-postayla ödemesi bekleyen misafir siparişi varsa reddeder. */
    public void requireNoPending(String ip, String email) {
        String normalizedIp = normalizeIp(ip);
        String normalizedEmail = normalizeEmail(email);
        Boolean pending = jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM orders o JOIN payments p ON p.order_id = o.id
                                WHERE o.user_id IS NULL AND p.status = 'PENDING'
                                  AND (o.guest_ip = :ip OR o.guest_email = :email))""",
                new MapSqlParameterSource().addValue("ip", normalizedIp).addValue("email", normalizedEmail),
                Boolean.class);
        if (Boolean.TRUE.equals(pending)) {
            throw new TooManyRequestsException(
                    "Ödemesi bekleyen bir misafir siparişiniz var. Önce onu ödeyin veya iptal edin "
                            + "(takip bağlantısından), ya da birkaç dakika sonra tekrar deneyin.");
        }
    }
}
