package com.sarikaya.e_ticaret.annotation;

import com.fasterxml.jackson.annotation.JacksonAnnotationsInside;
import tools.jackson.databind.annotation.JsonDeserialize;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Alan yalnızca JSON tam sayısı kabul eder; ondalık, metin ve boş metin istek gövdesi hatası olur
 * (bkz. {@link StrictIntegerDeserializer}). FlexibleBoolean ile aynı desen.
 */
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.FIELD, ElementType.METHOD, ElementType.PARAMETER})
@JacksonAnnotationsInside
@JsonDeserialize(using = StrictIntegerDeserializer.class)
public @interface StrictInteger {
}
