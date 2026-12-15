package com.example.demo.config;

import jakarta.annotation.PostConstruct;
import org.apache.coyote.http11.AbstractHttp11Protocol;
import org.apache.coyote.http2.Http2Protocol;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;

// Applies Tomcat 11.0.30 HTTP/1.1 + HTTP/2 flood limits matching api-gateway and fails fast in prod if the database password is blank or uses a dev placeholder.
@Configuration
public class TomcatHardeningConfig {

    private final Environment environment;
    private final String datasourcePassword;

    public TomcatHardeningConfig(
            Environment environment,
            @Value("${spring.datasource.password:}") String datasourcePassword) {
        this.environment = environment;
        this.datasourcePassword = datasourcePassword;
    }

    @PostConstruct
    void validateProdDatasourceConfig() {
        if (!environment.acceptsProfiles(Profiles.of("prod"))) {
            return;
        }
        if (datasourcePassword == null || datasourcePassword.isBlank()
                || "password".equals(datasourcePassword)
                || datasourcePassword.contains("local-dev")
                || datasourcePassword.contains("your_super_secret")) {
            throw new IllegalStateException("CRITICAL: Weak or missing SPRING_DATASOURCE_PASSWORD is forbidden in prod.");
        }
    }

    @Bean
    public WebServerFactoryCustomizer<TomcatServletWebServerFactory> tomcatHttp2HardeningCustomizer() {
        return factory -> factory.addConnectorCustomizers(connector -> {
            if (connector.getProtocolHandler() instanceof AbstractHttp11Protocol<?> http11) {
                http11.setMaxTrailerSize(4096);
            }
            for (var upgradeProtocol : connector.findUpgradeProtocols()) {
                if (upgradeProtocol instanceof Http2Protocol h2) {
                    h2.setMaxConcurrentStreams(100);
                    h2.setMaxHeaderCount(100);
                    h2.setMaxTrailerCount(20);
                    h2.setOverheadCountFactor(10);
                    h2.setOverheadResetFactor(50);
                    h2.setOverheadContinuationThreshold(1024);
                }
            }
        });
    }
}