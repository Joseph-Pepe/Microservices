package com.example.demo.resilience;

/**
 * Server-derived request criticality tiers (resolved strictly from verified JWT Authentication,
 * never from untrusted client headers).
 */
public enum RequestPriority {
    P0_CRITICAL("p0_critical"),
    P1_STANDARD("p1_standard"),
    P2_SHEDDABLE("p2_sheddable");

    private final String metricTag;

    RequestPriority(String metricTag) {
        this.metricTag = metricTag;
    }

    public String metricTag() {
        return metricTag;
    }
}