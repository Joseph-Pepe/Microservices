package com.example.demo.validation;

import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;

// Blocks NaN, ±Infinity, and overflow coordinates (|v| > 1e150) cleanly at the Bean Validation boundary (400 Bad Request) without polluting JSON serialization.
public class FiniteDoubleValidator implements ConstraintValidator<FiniteDouble, Double> {

    private double maxAbs;

    @Override
    public void initialize(FiniteDouble annotation) {
        this.maxAbs = annotation.maxAbs();
    }

    @Override
    public boolean isValid(Double value, ConstraintValidatorContext context) {
        if (value == null) {
            return false;
        }
        return Double.isFinite(value) && Math.abs(value) <= maxAbs;
    }
}