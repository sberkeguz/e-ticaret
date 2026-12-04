package com.sarikaya.e_ticaret.order.service;

import com.sarikaya.e_ticaret.order.entity.Order;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.regex.Pattern;

/**
 * Bir siparişe kimin erişebildiği: hesap sahibi (kullanıcı adı) ya da misafir (gizli takip anahtarı).
 * Erişimi olmayana sipariş "bulunamadı" denir (varlığı da sızmasın).
 */
public interface OrderAccess {
    boolean allows(Order order);

    static OrderAccess user(String username) {
        return order -> order.getUser() != null && username != null && username.equals(order.getUser().getUsername());
    }

    /** Misafir: siparişin saklanan özeti, verilen anahtarın özetiyle sabit sürede karşılaştırılır. */
    static OrderAccess guest(String token) {
        byte[] presented = GuestToken.isWellFormed(token)
                ? GuestToken.hash(token).getBytes(StandardCharsets.US_ASCII) : null;
        return order -> presented != null && order.getUser() == null && order.getGuestTokenHash() != null
                && MessageDigest.isEqual(presented, order.getGuestTokenHash().getBytes(StandardCharsets.US_ASCII));
    }

    /** Misafir siparişinin gizli takip anahtarı: 32 rastgele bayt, URL'de güvenli base64 (43 karakter). */
    final class GuestToken {
        private static final SecureRandom RANDOM = new SecureRandom();
        private static final Pattern FORMAT = Pattern.compile("[A-Za-z0-9_-]{43}");

        private GuestToken() {
        }

        public static String generate() {
            byte[] bytes = new byte[32];
            RANDOM.nextBytes(bytes);
            return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        }

        public static boolean isWellFormed(String token) {
            return token != null && FORMAT.matcher(token).matches();
        }

        /** SHA-256 özeti, küçük harf hex (64 karakter). Anahtar 256 bit rastgele olduğu için tuz gerekmez. */
        public static String hash(String token) {
            try {
                return HexFormat.of().formatHex(
                        MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.US_ASCII)));
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
        }
    }
}
