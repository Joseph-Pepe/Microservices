package com.example.demo.model;

import com.example.demo.validation.FiniteDouble;

// [Layer 2]: defines and stores the data.
public record Vector3D(
        @FiniteDouble double x,
        @FiniteDouble double y,
        @FiniteDouble double z
) {
}