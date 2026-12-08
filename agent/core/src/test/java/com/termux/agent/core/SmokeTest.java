package com.termux.agent.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.Test;

class SmokeTest {

    @Test
    void agentCoreExposesVersion() {
        assertEquals("0.1.0", AgentCore.version());
    }

    @Test
    void dependenciesAreAvailable() {
        assertNotNull(new Gson().toJson(new JsonObject()));
        assertNotNull(new OkHttpClient());
    }
}
