package com.example.demo.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;

import java.time.Instant;

@Entity // Turns this class into a table
@Table(
        name = "vector_calculations",
        indexes = @Index(name = "idx_vector_calc_owner_time", columnList = "owner_subject, calculated_at DESC, id DESC")
) // This will be the name of your table in Postgres ()
public class VectorCalculation {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id; // The primary key (auto-increments: 1, 2, 3...)

    @Column(name = "owner_subject", nullable = false, length = 128)
    private String ownerSubject;

    @Column(nullable = false)
    private double x;

    @Column(nullable = false)
    private double y;

    @Column(nullable = false)
    private double z;

    @Column(nullable = false)
    private double magnitude; // The answer we calculated

    @Column(name = "calculated_at", nullable = false)
    private Instant calculatedAt;  // When did it happen?

    // --- Empty Constructor required by Hibernate ---
    protected VectorCalculation() {
    }

    // --- Constructor for us to use ---
    public VectorCalculation(String ownerSubject, double x, double y, double z, double magnitude) {
        this.ownerSubject = (ownerSubject == null || ownerSubject.isBlank()) ? "system" : ownerSubject;
        this.x = x;
        this.y = y;
        this.z = z;
        this.magnitude = magnitude;
        this.calculatedAt = Instant.now();
    }

    // --- Getters and Setters ---
    public Long getId() { return id; }
    public String getOwnerSubject() { return ownerSubject; }
    public double getX() { return x; }
    public double getY() { return y; }
    public double getZ() { return z; }
    public double getMagnitude() { return magnitude; }
    public Instant getCalculatedAt() { return calculatedAt; }
}