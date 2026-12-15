package com.example.demo.services;

import com.example.demo.model.Vector3D;
import com.example.demo.model.VectorCalculation;
import com.example.demo.model.VectorCalculationResponse;
import com.example.demo.repository.VectorCalculationRepository;
import com.example.demo.model.VectorPair;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

// [Layer 3]: brain that handles the business logic (i.e., math, calculations).

// [@Service]: tells Spring: "I am a worker. Create one instance of me and share me wherever I am needed."
@Service
public class Vector3DService {

    private static final Logger log = LoggerFactory.getLogger(Vector3DService.class);
    private static final int MAX_PAGE_SIZE = 100;
    private static final double MAX_FINITE_FACTOR = 1e150;
    private static final Pattern NUMERIC_ID_PATTERN = Pattern.compile("^[0-9]{1,19}$");

    // 1. Inject the Database Bridge
    private final VectorCalculationRepository repository;

    public Vector3DService(VectorCalculationRepository repository) {
        this.repository = repository;
    }

    // All the actual math lives here now!
    // curl -v -u admin:vector-secret-123 -X POST http://localhost:8080/api/vectors/addVectors -H "Content-Type: application/json" -d "{\"v1\": {\"x\": 1.0, \"y\": 2.0, \"z\": 3.0}, \"v2\": {\"x\": 4.0, \"y\": 5.0, \"z\": 6.0}}"
    public Vector3D addVectors(VectorPair vPair) {
        double x = vPair.v1().x() + vPair.v2().x();
        double y = vPair.v1().y() + vPair.v2().y();
        double z = vPair.v1().z() + vPair.v2().z();
        ensureFiniteResult(x, y, z);
        return new Vector3D(x, y, z);
    }

    // Scale a Vector
    public Vector3D scaleVector(Vector3D vector, double factor) {
        if (!Double.isFinite(factor) || Math.abs(factor) > MAX_FINITE_FACTOR) {
            throw new IllegalArgumentException("Scale factor must be a finite number within [-1e150, 1e150].");
        }
        double x = vector.x() * factor;
        double y = vector.y() * factor;
        double z = vector.z() * factor;
        ensureFiniteResult(x, y, z);
        return new Vector3D(x, y, z);
    }

    // 2. Calculate Magnitude & SAVE to the database
    @CircuitBreaker(name = "vectorDbService")
    @Transactional(timeout = 5)
    public double calculateMagnitude(Vector3D vector, String ownerSubject) {
        double magnitude = computeOverflowSafeMagnitude(vector.x(), vector.y(), vector.z());
        if (!Double.isFinite(magnitude)) {
            throw new IllegalArgumentException("Vector magnitude overflowed finite double range.");
        }

        log.debug("Persisting magnitude calculation for subject '{}'", ownerSubject);

        // Calculate the math (sqrt(x^2 + y^2 + z^2))
        // Create the database record
        VectorCalculation calculation = new VectorCalculation(
                ownerSubject, vector.x(), vector.y(), vector.z(), magnitude);

        // SAVE IT PERMANENTLY TO POSTGRESQL!
        repository.save(calculation);
        return magnitude;
    }

    // 3. Let the user view the database history!
    @CircuitBreaker(name = "vectorDbService")
    @Transactional(readOnly = true, timeout = 5)
    public Page<VectorCalculationResponse> getCalculationHistory(
            String ownerSubject,
            boolean isAdmin,
            int page,
            int size) {
        int safePage = Math.max(0, page);
        int safeSize = Math.clamp(size, 1, MAX_PAGE_SIZE);
        var pageable = PageRequest.of(
                safePage,
                safeSize,
                Sort.by(Sort.Order.desc("calculatedAt"), Sort.Order.desc("id"))
        );

        Page<VectorCalculation> result = isAdmin
                ? repository.findAll(pageable)
                : repository.findByOwnerSubject(ownerSubject, pageable);
        return result.map(VectorCalculationResponse::from);
    }

    @CircuitBreaker(name = "vectorDbService")
    @Transactional(readOnly = true, timeout = 5)
    public List<VectorCalculationResponse> searchHistoryById(
            String keyword,
            String ownerSubject,
            boolean isAdmin) {
        if (keyword == null || !NUMERIC_ID_PATTERN.matcher(keyword.trim()).matches()) {
            throw new IllegalArgumentException("Search keyword must be a positive numeric ID (1-19 digits).");
        }
        long id;
        try {
            id = Long.parseLong(keyword.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Search keyword exceeds 64-bit integer range.");
        }

        log.debug("Indexed lookup for calculation id={} (subject='{}', admin={})", id, ownerSubject, isAdmin);
        Optional<VectorCalculation> match = isAdmin
                ? repository.findById(id)
                : repository.findByIdAndOwnerSubject(id, ownerSubject);
        return match.map(e -> List.of(VectorCalculationResponse.from(e))).orElseGet(List::of);
    }

    /**
     * Overflow-safe Euclidean norm: scales by max(|x|, |y|, |z|) so squaring never overflows at ~1.34e154.
     */
    static double computeOverflowSafeMagnitude(double x, double y, double z) {
        double ax = Math.abs(x);
        double ay = Math.abs(y);
        double az = Math.abs(z);
        double max = Math.max(ax, Math.max(ay, az));
        if (max == 0.0) {
            return 0.0;
        }
        double dx = ax / max;
        double dy = ay / max;
        double dz = az / max;
        return max * Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    private static void ensureFiniteResult(double x, double y, double z) {
        if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)) {
            throw new IllegalArgumentException("Resulting vector coordinates overflowed finite double range.");
        }
    }
}