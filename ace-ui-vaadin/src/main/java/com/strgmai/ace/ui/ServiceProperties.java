package com.strgmai.ace.ui;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.io.Serializable;
import java.time.Duration;

/**
 * Location and HTTP budgets of ace-service. Serializable so views can hold
 * the ServiceClient across UI session serialization (V-3).
 */
@ConfigurationProperties(prefix = "ace.service")
public record ServiceProperties(
        @DefaultValue("http://127.0.0.1:8765") String baseUrl,
        @DefaultValue("2s") Duration connectTimeout,
        @DefaultValue("15s") Duration readTimeout,
        // #178: GET /api/preflight drives a real gradle build+test on the positive control
        // (docker daemon, git, the pinned JDK, the model server, then a full test run) in one
        // synchronous call - the ordinary 15s readTimeout above is sized for fast REST
        // round-trips and routinely fires before the backend's own check finishes.
        @DefaultValue("5m") Duration preflightReadTimeout
) implements Serializable {

    /**
     * Pinned like the sibling session-serializable classes (ServiceClient, JobLiveState):
     * the compiler-derived UID would change on any field addition/rename and break
     * restore of previously persisted UI sessions with InvalidClassException.
     */
    private static final long serialVersionUID = 1L;
}
