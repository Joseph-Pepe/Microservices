package com.example.demo.services;

import com.example.demo.model.Vector3D;
import com.example.demo.model.VectorCalculation;
import com.example.demo.model.VectorPair;
import com.example.demo.repository.VectorCalculationRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

// No dependency on the web server.
@ExtendWith(MockitoExtension.class) // Tells JUnit to use Mockito
class Vector3DServiceTest {
 
    @Mock // Creates the fake database bridge automatically
    private VectorCalculationRepository mockRepository;

    @InjectMocks // Creates the Service and automatically shoves the @Mock into its constructor!
    private Vector3DService vectorService; // Instantiate the service we want to test

    // ===================================
    // ANNOTATIONS (@Mock & @InjectMocks)
    // ===================================
    /*
        - @Mock & @InjectMocks allows us to not have to write this setUp function. 
        - It does it automatically.

        @BeforeEach
        void setUp() {
            // 2. Create a "fake" database bridge that won't actually try to hit Postgres
            mockRepository = Mockito.mock(VectorCalculationRepository.class);

            // 3. Pass the fake repository into the service, satisfying the new constructor!
            vectorService = new Vector3DService(mockRepository);
        }
    */
    
    // [@Test]: unit test the pure math and logic in isolation
    @Test
    void testAddVectors() {
        // 1. Arrange: Set up the data, Act: Call the method
        Vector3D result = vectorService.addVectors(
                new VectorPair(new Vector3D(1.0, 2.0, 3.0), new Vector3D(4.0, 5.0, 6.0)));

        // 3. Assert: Verify the outcome
        assertEquals(5.0, result.x(), "X coordinate should be 5.0");
        assertEquals(7.0, result.y(), "Y coordinate should be 7.0");
        assertEquals(9.0, result.z(), "Z coordinate should be 9.0");
    }

    @Test
    void testCalculateMagnitude_shouldBeOverflowSafeAndPersistOwner() {
        // 3e200, 4e200, 0 would overflow Math.pow(x, 2) to Infinity, but scaled norm returns exact 5e200
        double largeNorm = Vector3DService.computeOverflowSafeMagnitude(3e200, 4e200, 0.0);
        assertThat(largeNorm).isFinite().isCloseTo(5e200, org.assertj.core.data.Offset.offset(1e186));

        double mag = vectorService.calculateMagnitude(new Vector3D(3.0, 4.0, 12.0), "alice");
        assertThat(mag).isEqualTo(13.0);
        verify(mockRepository).save(any(VectorCalculation.class));
    }

    @Test
    void testSearchHistoryById_shouldRejectWildcardsAndUseIndexedOwnerLookup() {
        assertThatThrownBy(() -> vectorService.searchHistoryById("%", "alice", false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("numeric ID");

        var calc = new VectorCalculation("alice", 3.0, 4.0, 0.0, 5.0);
        when(mockRepository.findByIdAndOwnerSubject(42L, "alice")).thenReturn(Optional.of(calc));

        var results = vectorService.searchHistoryById("42", "alice", false);
        assertThat(results).hasSize(1);
        assertThat(results.get(0).magnitude()).isEqualTo(5.0);
    }

    @Test
    void testGetCalculationHistory_shouldClampPageSizeTo100AndScopeByOwner() {
        when(mockRepository.findByOwnerSubject(eq("alice"), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of()));

        vectorService.getCalculationHistory("alice", false, -5, 10_000);

        verify(mockRepository).findByOwnerSubject(
                eq("alice"),
                org.mockito.ArgumentMatchers.argThat(p -> p.getPageNumber() == 0 && p.getPageSize() == 100)
        );
    }
}