package com.sarikaya.e_ticaret.review.entity;

/**
 * Admin'in reddetme sebebi; kullanıcıya kısa Türkçe açıklamasıyla gösterilir. Yakalanan kelimenin kendisi
 * hiçbir yerde saklanmaz ve gösterilmez.
 */
public enum RejectReason {
    LINK("bağlantı içeriyor"),
    CONTACT("kişisel iletişim bilgisi içeriyor"),
    INAPPROPRIATE("uygunsuz ifade"),
    FORMAT("okunması zor biçim");

    private final String label;

    RejectReason(String label) {
        this.label = label;
    }

    public String label() {
        return label;
    }
}
