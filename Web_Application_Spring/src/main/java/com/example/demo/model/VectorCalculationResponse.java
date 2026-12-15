package com.example.demo.model;

import java.time.Instant;

// Decouples the REST JSON contract from the JPA entity (VS-FP5) while keeping exact field names.
public record VectorCalculationResponse(
        Long id,
        double x,
        double y,
        double z,
        double magnitude,
        Instant calculatedAt
) {
    public static VectorCalculationResponse from(VectorCalculation entity) {
        return new VectorCalculationResponse(
                entity.getId(),
                entity.getX(),
                entity.getY(),
                entity.getZ(),
                entity.getMagnitude(),
                entity.getCalculatedAt()
        );
    }
}