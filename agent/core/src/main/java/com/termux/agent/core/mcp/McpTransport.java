package com.termux.agent.core.mcp;

import com.google.gson.JsonObject;

import java.io.IOException;

/** Carries JSON-RPC messages to and from one MCP server. */
public interface McpTransport {

    interface Receiver {
        /** A message from the server (response, request or notification). */
        void onMessage(JsonObject message);

        /** The connection ended; pending requests should fail with {@code reason}. */
        void onClosed(String reason);
    }

    void start(Receiver receiver) throws IOException;

    void send(JsonObject message) throws IOException;

    void close();

    /** Extra detail for error messages (e.g. the tail of a process' stderr), or "". */
    String diagnostics();
}
