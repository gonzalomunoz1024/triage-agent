package com.triage.agent.devin.adapters.outbound;

import java.time.Duration;

import org.springframework.web.reactive.function.client.WebClient;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.triage.agent.devin.config.DevinProperties;

/** Lets tests build the adapter with a short retry backoff. */
public final class DevinHttpAdapterAccess {

    private DevinHttpAdapterAccess() {
    }

    public static DevinHttpAdapter create(DevinProperties properties, DevinTokenProvider tokens, ObjectMapper mapper,
            WebClient.Builder builder, Duration backoff) {
        return new DevinHttpAdapter(properties, tokens, mapper, builder, backoff);
    }
}
