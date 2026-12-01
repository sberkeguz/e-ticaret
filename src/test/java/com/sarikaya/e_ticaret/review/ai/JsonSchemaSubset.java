package com.sarikaya.e_ticaret.review.ai;

import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * YALNIZ TEST: JSON Schema (2020-12) anahtar kelimelerinin küçük bir alt kümesini uygulayan doğrulayıcı.
 * services/review-ai-service/contract/*.schema.json dosyalarını örnek mesajlara karşı denemek için.
 *
 * Neden kütüphane değil: projede JSON şema kütüphanesi yok; yaygın Java doğrulayıcıları Jackson 2 ya da org.json
 * üzerine kurulu, backend ise Jackson 3 kullanıyor. Üç küçük şema için ikinci bir JSON yığını eklemek yerine
 * şemalarda kullanılan anahtar kelimeler burada uygulanır.
 *
 * Güvence: doğrulamadan önce şema ağacının TAMAMINI (properties, items, additionalProperties alt şemaları; örnekte
 * bulunmayan alanlarınki dahil) tarar; tanımadığı her anahtar kelimede (ör. "format", "$ref", "oneOf", yanlış
 * yazılmış "maxLenght") ya da tür adında IllegalArgumentException atar. Böylece şemaya buradan denetlenmeyen bir
 * kural sessizce eklenemez; eklenecekse önce burada uygulanır.
 *
 * Desteklenen: type (tek ya da dizi), const, enum, required, properties, additionalProperties (boolean ya da
 * şema), minLength / maxLength (Unicode kod noktası sayısı, Python len() ile aynı), pattern, minimum / maximum,
 * items, minItems / maxItems.
 * Yalnız açıklama olan: $schema, $id, title, description, $comment, examples.
 *
 * pattern: ECMA-262 gibi bağlanmamış arama (şemalar ^...$ ile bağlar). ECMA'da bayraksız "$" YALNIZ metnin
 * sonudur; Java'nın "$"ı ise sondaki satır sonundan ("\n", "\r\n" vb.) önce de eşleşir. Bu yüzden karakter
 * sınıfı dışındaki kaçırılmamış "$", Java'ya "\z" (yalnız metin sonu) olarak verilir. Başka ECMA/Java farkı
 * (ör. "\s"in kapsamı) çevrilmez; şemalar bunları kullanmamalı.
 */
final class JsonSchemaSubset {
    private static final Set<String> ANNOTATIONS = Set.of("$schema", "$id", "title", "description", "$comment", "examples");
    private static final Set<String> ASSERTIONS = Set.of("type", "const", "enum", "required", "properties",
            "additionalProperties", "minLength", "maxLength", "pattern", "minimum", "maximum", "items", "minItems", "maxItems");
    private static final Set<String> TYPES = Set.of("object", "array", "string", "boolean", "null", "number", "integer");

    private JsonSchemaSubset() {
    }

    /** Boş liste: geçerli. Her hata "/json/işaretçi: açıklama" biçimindedir. Şemada desteklenmeyen kural varsa atar. */
    static List<String> validate(JsonNode schema, JsonNode instance) {
        checkSchema(schema, "#");
        List<String> errors = new ArrayList<>();
        validate(schema, instance, "", errors);
        return errors;
    }

    /** Şema ağacının tamamını örnekten bağımsız gezer: her düğüm nesne, her anahtar kelime ve tür adı tanınıyor. */
    private static void checkSchema(JsonNode schema, String at) {
        if (!schema.isObject()) {
            throw new IllegalArgumentException("şema nesne değil: " + at);
        }
        for (String keyword : schema.propertyNames()) {
            if (!ANNOTATIONS.contains(keyword) && !ASSERTIONS.contains(keyword)) {
                throw new IllegalArgumentException("desteklenmeyen anahtar kelime '" + keyword + "' (" + at + ")");
            }
        }
        JsonNode type = schema.get("type");
        if (type != null) {
            for (JsonNode t : type.isArray() ? type.values() : List.of(type)) {
                if (!t.isString() || !TYPES.contains(t.stringValue())) {
                    throw new IllegalArgumentException("bilinmeyen tür " + t + " (" + at + "/type)");
                }
            }
        }
        if (schema.has("pattern")) {
            ecmaPattern(schema.get("pattern").stringValue()); // derlenemeyen desen de şema hatasıdır
        }
        JsonNode properties = schema.get("properties");
        if (properties != null) {
            if (!properties.isObject()) {
                throw new IllegalArgumentException("properties nesne değil (" + at + ")");
            }
            for (Map.Entry<String, JsonNode> p : properties.properties()) {
                checkSchema(p.getValue(), at + "/properties/" + p.getKey());
            }
        }
        if (schema.has("items")) {
            checkSchema(schema.get("items"), at + "/items");
        }
        JsonNode additional = schema.get("additionalProperties");
        if (additional != null && !additional.isBoolean()) {
            checkSchema(additional, at + "/additionalProperties");
        }
    }

    /** ECMA-262 desenini Java'ya çevirir: karakter sınıfı dışındaki kaçırılmamış "$" → "\z". */
    private static Pattern ecmaPattern(String ecma) {
        StringBuilder java = new StringBuilder(ecma.length() + 4);
        boolean inClass = false;
        for (int i = 0; i < ecma.length(); i++) {
            char c = ecma.charAt(i);
            if (c == '\\' && i + 1 < ecma.length()) {
                java.append(c).append(ecma.charAt(++i)); // kaçırılmış karakter olduğu gibi
            } else if (inClass) {
                inClass = c != ']';
                java.append(c);
            } else if (c == '[') {
                inClass = true;
                java.append(c);
                // "[]" ve "[^]" ECMA'da geçerli ama Java'da "]" ilk karakterse düz karakterdir; şemalar kullanmıyor.
            } else if (c == '$') {
                java.append("\\z");
            } else {
                java.append(c);
            }
        }
        return Pattern.compile(java.toString());
    }

    private static void validate(JsonNode schema, JsonNode node, String path, List<String> errors) {
        String at = path.isEmpty() ? "/" : path;

        JsonNode type = schema.get("type");
        if (type != null) {
            boolean ok = false;
            List<String> names = new ArrayList<>();
            for (JsonNode t : type.isArray() ? type.values() : List.of(type)) {
                names.add(t.stringValue());
                ok |= hasType(node, t.stringValue());
            }
            if (!ok) {
                errors.add(at + ": tür " + names + " olmalı");
                return; // türü yanlış düğümde diğer kurallar anlamsız hata üretir
            }
        }
        if (schema.has("const") && !schema.get("const").equals(node)) {
            errors.add(at + ": " + schema.get("const") + " olmalı");
        }
        if (schema.has("enum")) {
            boolean found = false;
            for (JsonNode option : schema.get("enum").values()) {
                found |= option.equals(node);
            }
            if (!found) {
                errors.add(at + ": izin verilen değerlerden biri değil " + schema.get("enum"));
            }
        }

        if (node.isString()) {
            int length = node.stringValue().codePointCount(0, node.stringValue().length());
            if (schema.has("minLength") && length < schema.get("minLength").intValue()) {
                errors.add(at + ": en az " + schema.get("minLength").intValue() + " karakter olmalı");
            }
            if (schema.has("maxLength") && length > schema.get("maxLength").intValue()) {
                errors.add(at + ": en fazla " + schema.get("maxLength").intValue() + " karakter olmalı");
            }
            if (schema.has("pattern") && !ecmaPattern(schema.get("pattern").stringValue()).matcher(node.stringValue()).find()) {
                errors.add(at + ": desene uymuyor " + schema.get("pattern").stringValue());
            }
        }

        if (node.isNumber()) {
            BigDecimal value = node.decimalValue();
            if (schema.has("minimum") && value.compareTo(schema.get("minimum").decimalValue()) < 0) {
                errors.add(at + ": en az " + schema.get("minimum") + " olmalı");
            }
            if (schema.has("maximum") && value.compareTo(schema.get("maximum").decimalValue()) > 0) {
                errors.add(at + ": en fazla " + schema.get("maximum") + " olmalı");
            }
        }

        if (node.isArray()) {
            if (schema.has("minItems") && node.size() < schema.get("minItems").intValue()) {
                errors.add(at + ": en az " + schema.get("minItems").intValue() + " öğe olmalı");
            }
            if (schema.has("maxItems") && node.size() > schema.get("maxItems").intValue()) {
                errors.add(at + ": en fazla " + schema.get("maxItems").intValue() + " öğe olmalı");
            }
            if (schema.has("items")) {
                for (int i = 0; i < node.size(); i++) {
                    validate(schema.get("items"), node.get(i), path + "/" + i, errors);
                }
            }
        }

        if (node.isObject()) {
            if (schema.has("required")) {
                for (JsonNode name : schema.get("required").values()) {
                    if (!node.has(name.stringValue())) {
                        errors.add(at + ": '" + name.stringValue() + "' alanı zorunlu");
                    }
                }
            }
            JsonNode properties = schema.get("properties");
            JsonNode additional = schema.get("additionalProperties");
            for (Map.Entry<String, JsonNode> field : node.properties()) {
                String childPath = path + "/" + field.getKey();
                if (properties != null && properties.has(field.getKey())) {
                    validate(properties.get(field.getKey()), field.getValue(), childPath, errors);
                } else if (additional != null && additional.isBoolean()) {
                    if (!additional.booleanValue()) {
                        errors.add(childPath + ": şemada olmayan alan");
                    }
                } else if (additional != null) {
                    validate(additional, field.getValue(), childPath, errors);
                }
            }
        }
    }

    private static boolean hasType(JsonNode node, String type) {
        return switch (type) {
            case "object" -> node.isObject();
            case "array" -> node.isArray();
            case "string" -> node.isString();
            case "boolean" -> node.isBoolean();
            case "null" -> node.isNull();
            case "number" -> node.isNumber();
            // JSON Schema: kesirsiz sayı tam sayıdır (1.0 dahil).
            case "integer" -> node.isIntegralNumber() || (node.isNumber() && node.canConvertToExactIntegral());
            default -> throw new IllegalArgumentException("bilinmeyen tür: " + type);
        };
    }
}
