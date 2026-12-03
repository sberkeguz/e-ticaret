package com.sarikaya.e_ticaret.annotation;

import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;

/**
 * Yalnızca JSON tam sayısını (ör. {@code 5}) Integer'a çevirir. Ondalık ({@code 4.5}, {@code 5.0}), metin
 * ({@code "5"}, {@code ""}), true/false, dizi ve int aralığını aşan sayı hata fırlatır; Jackson'ın varsayılan
 * gevşek dönüşümü ("5" → 5, 4.5 → 4) burada kapalıdır. JSON {@code null} bu sınıfa gelmez, alan null kalır;
 * zorunluluk denetimi alanı kullanan koddadır.
 */
public class StrictIntegerDeserializer extends ValueDeserializer<Integer> {

    @Override
    public Integer deserialize(JsonParser p, DeserializationContext ctxt) {
        if (p.currentToken() != JsonToken.VALUE_NUMBER_INT) {
            return (Integer) ctxt.handleUnexpectedToken(Integer.class, p);
        }
        if (p.getNumberType() != JsonParser.NumberType.INT) {
            throw ctxt.weirdNumberException(p.getNumberValue(), Integer.class, "Tam sayı aralığının dışında");
        }
        return p.getIntValue();
    }
}
