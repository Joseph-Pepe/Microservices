package com.example.demo.config;

import org.jspecify.annotations.Nullable;
import org.springframework.aot.hint.MemberCategory;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.RuntimeHintsRegistrar;
import org.springframework.cloud.gateway.server.mvc.filter.SimpleFilterSupplier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.ImportRuntimeHints;

// Registers InternalAuthFilterFunctions as a Spring Cloud Gateway Server WebMVC SimpleFilterSupplier bean so - SignInternalAuth resolves in application.yml.
@Configuration
@ImportRuntimeHints(InternalAuthFilterConfig.GatewayFilterRuntimeHints.class)
public class InternalAuthFilterConfig {

    @Bean
    public SimpleFilterSupplier internalAuthFilterSupplier() {
        return new SimpleFilterSupplier(InternalAuthFilterFunctions.class);
    }

    static class GatewayFilterRuntimeHints implements RuntimeHintsRegistrar {
        @Override
        public void registerHints(RuntimeHints hints, @Nullable ClassLoader classLoader) {
            hints.reflection().registerType(
                    InternalAuthFilterFunctions.class,
                    MemberCategory.INVOKE_PUBLIC_METHODS
            );
        }
    }
}