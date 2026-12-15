package com.example.demo.controllers;

import com.example.demo.model.Vector3D;
import com.example.demo.model.VectorCalculationResponse;
import com.example.demo.model.VectorPair;
import com.example.demo.security.InternalAuthTokenVerifier;
import com.example.demo.security.InternalAuthTokenVerifier.InternalPrincipal;
import com.example.demo.services.Vector3DService;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.data.domain.Page;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

// ==========================================================================
// [Layer 1]: handles HTTP requests (i.e., hands the data over to a service).
// ==========================================================================
/*
    // Secure Perimeter Check: If a hacker hits port 8081 directly bypassing port 8080, reject them! 
    // Not needed since GatewaySecurityFilter does this.
    if (gatewayAuth == null || !gatewayAuth.equals("true")) {
        // Microservice stricty enforces that incoming requests only originate from trusted API gateway by intercepting the X-Gateway-Validated header.
        throw new org.springframework.web.server.ResponseStatusException(
            org.springframework.http.HttpStatus.FORBIDDEN, 
            "Internal Perimeter Violation: Direct endpoint microservice requests are blocked."
        );
    }
*/
@RestController
@RequestMapping("/api/vectors")
@Tag(name = "Vector Mathematics API", description = "Endpoints for 3D vector operations and calculations")
public class Vector3DController {

    // 1. Declare the service as a final variable (i.e., hires our new service).
    private final Vector3DService vectorService;

    // 2. Constructor Injection: Spring automatically passes the service in when it builds the controller (i.e., dependency injection)
    public Vector3DController(Vector3DService vectorService) {
        this.vectorService = vectorService;
    }

    @GetMapping("/ping")
    public String ping() {
        return "Controller and Service are successfully connected!";
    }

    // Add Vectors
    // curl -X POST http://localhost:8080/api/vectors/addVectors -H "Content-Type: application/json" -d "{\"v1\": {\"x\": 1.0, \"y\": 2.0, \"z\": 3.0}, \"v2\": {\"x\": 4.0, \"y\": 5.0, \"z\": 6.0}}"
    @PostMapping("/addVectors")
    public Vector3D addVectors(
            // Gives SpringDoc's documentation engine a hint on how to serialize a record into the Open API (Swagger) specification.
            @io.swagger.v3.oas.annotations.parameters.RequestBody(
                    description = "Pair of 3D vectors to add together",
                    required = true
            ) @Valid @RequestBody VectorPair vPair) { // @Valid means check the rules in VectorPair before letting this data inside.
        // 3. The Controller just delegates the work to the Service!
        return vectorService.addVectors(vPair);
    }

    // Scale a Vector
    // curl -X POST http://localhost:8080/api/vectors/scale/3 -H "Content-Type: application/json" -d "{\"x\": 1.0, \"y\": 2.0, \"z\": 3.0}"
    @PostMapping("/scale/{factor}")
    public Vector3D scaleVector(
            @io.swagger.v3.oas.annotations.parameters.RequestBody(
                    description = "Scales a 3D vector",
                    required = true
            ) @Valid @RequestBody Vector3D vector,
            @PathVariable double factor) {
        return vectorService.scaleVector(vector, factor);
    }

    // Calculate Magnitude & SAVE to the database
    // curl -X POST http://localhost:8080/api/vectors/calculateMagnitude -H "Content-Type: application/json" -d "{\"x\": 1.0, \"y\": 2.0, \"z\": 3.0}"
    // curl -u "Authorization: Bearer mock-test-token" -X POST http://localhost:8080/api/vectors/calculateMagnitude -H "Content-Type: application/json" -d "{\"x\": 3.0, \"y\": 4.0, \"z\": 0.0}"
    // http://localhost:8081/swagger-ui.html in browser to inspect this API.
    @PostMapping("/calculateMagnitude")
    public double calculateMagnitude(
            @io.swagger.v3.oas.annotations.parameters.RequestBody(
                    description = "3D vector's magnitude",
                    required = true
            ) @Valid @RequestBody Vector3D vector,
            HttpServletRequest request) {
        InternalPrincipal principal = resolvePrincipal(request);

        // If the code reaches this line, the GatewaySecurityFilter already approved it. Drops unauthorized traffic at the servlet layer, saving spring the effort of routing it to a controller.
        return vectorService.calculateMagnitude(vector, principal.subject());
    }

    // Let the user view the database history!
    // curl -v -u "Authorization: Bearer mock-test-token" http://localhost:8080/api/vectors/history
    @GetMapping("/history")
    public ResponseEntity<List<VectorCalculationResponse>> getCalculationHistory(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            HttpServletRequest request) {
        InternalPrincipal principal = resolvePrincipal(request);
        Page<VectorCalculationResponse> slice = vectorService.getCalculationHistory(
                principal.subject(), principal.isAdmin(), page, size);

        return ResponseEntity.ok()
                .header("X-Page", String.valueOf(slice.getNumber()))
                .header("X-Page-Size", String.valueOf(slice.getSize()))
                .header("X-Total-Elements", String.valueOf(slice.getTotalElements()))
                .body(slice.getContent());
    }

    // 4. Search history by ID
    // curl -v -u "Authorization: Bearer mock-test-token" "http://localhost:8080/api/vectors/search?keyword=1"
    @GetMapping("/search")
    public List<VectorCalculationResponse> searchHistoryById(
            @RequestParam("keyword") String keyword,
            HttpServletRequest request) {
        InternalPrincipal principal = resolvePrincipal(request);
        return vectorService.searchHistoryById(keyword, principal.subject(), principal.isAdmin());
    }

    private static InternalPrincipal resolvePrincipal(HttpServletRequest request) {
        Object attr = request.getAttribute(InternalAuthTokenVerifier.PRINCIPAL_ATTRIBUTE);
        if (attr instanceof InternalPrincipal principal) {
            return principal;
        }
        throw new IllegalStateException("Missing authenticated InternalPrincipal attribute");
    }
}