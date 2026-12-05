package com.arthur.jdragresume.common;

import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;

import java.nio.charset.StandardCharsets;

public class Utf8MaxBytesValidator implements ConstraintValidator<Utf8MaxBytes, String> {
    private int maxBytes;

    @Override
    public void initialize(Utf8MaxBytes constraintAnnotation) {
        if (constraintAnnotation.value() < 0) {
            throw new IllegalArgumentException("maxBytes must not be negative");
        }
        this.maxBytes = constraintAnnotation.value();
    }

    @Override
    public boolean isValid(String value, ConstraintValidatorContext context) {
        if (value == null) {
            return true;
        }
        if (value.length() > maxBytes) {
            return false;
        }
        return value.getBytes(StandardCharsets.UTF_8).length <= maxBytes;
    }
}
