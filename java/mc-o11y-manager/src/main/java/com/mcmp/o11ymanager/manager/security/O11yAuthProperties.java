package com.mcmp.o11ymanager.manager.security;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "o11y.auth")
public class O11yAuthProperties {

    private boolean enabled = true;

    private String username = "default";

    private String password = "default";

    private String iamCertsUrl = "";

    private long jwksCacheTtlSeconds = 300;

    private int jwksConnectTimeoutMs = 3000;

    private int jwksReadTimeoutMs = 3000;
}
