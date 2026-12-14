package com.example.demo.security;

import org.springframework.http.HttpHeaders;

import java.net.URI;

/**
 * FP-S4: Cloud-agnostic SPI for attaching platform-level service-to-service identity headers
 * (e.g., GCP Cloud Run OIDC X-Serverless-Authorization, AWS SigV4, Azure Managed Identity)
 * after end-user Authorization credentials have been stripped at the gateway edge.
 */
@FunctionalInterface
public interface OutboundServiceAuthProvider {

    OutboundServiceAuthProvider NO_OP = (headers, targetUri) -> {
    };

    void apply(HttpHeaders headers, URI targetUri);
}