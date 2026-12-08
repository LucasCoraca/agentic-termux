package com.termux.agent.core.mcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

/** A tiny MCP server used by tests: tools "echo" and "fail"; answers in JSON per line. */
public final class FakeMcpServer {

    public static void main(String[] args) throws Exception {
        PrintStream out = new PrintStream(System.out, true, "UTF-8");
        System.err.println("fake server starting");
        out.println("not json banner");
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        String line;
        while ((line = in.readLine()) != null) {
            JsonObject reply = handle(JsonParser.parseString(line).getAsJsonObject());
            if (reply != null) {
                out.println(reply);
            }
        }
    }

    static JsonObject handle(JsonObject msg) {
        if (!msg.has("id") || !msg.has("method")) {
            return null;
        }
        String method = msg.get("method").getAsString();
        JsonObject result = new JsonObject();
        switch (method) {
            case "initialize": {
                result.addProperty("protocolVersion", "2025-06-18");
                JsonObject info = new JsonObject();
                info.addProperty("name", "fake");
                info.addProperty("version", "1.0");
                result.add("serverInfo", info);
                result.add("capabilities", new JsonObject());
                result.addProperty("instructions", "Use echo to repeat things.");
                break;
            }
            case "tools/list": {
                JsonArray tools = new JsonArray();
                tools.add(tool("echo", "Echo the text back"));
                tools.add(tool("fail", "Always fails"));
                result.add("tools", tools);
                break;
            }
            case "tools/call": {
                JsonObject params = msg.getAsJsonObject("params");
                String name = params.get("name").getAsString();
                JsonArray content = new JsonArray();
                JsonObject text = new JsonObject();
                text.addProperty("type", "text");
                if (name.equals("echo")) {
                    text.addProperty("text", "echo: " + params.getAsJsonObject("arguments").get("text").getAsString());
                } else {
                    text.addProperty("text", "boom");
                    result.addProperty("isError", true);
                }
                content.add(text);
                result.add("content", content);
                break;
            }
            default: {
                JsonObject reply = new JsonObject();
                reply.addProperty("jsonrpc", "2.0");
                reply.add("id", msg.get("id"));
                JsonObject err = new JsonObject();
                err.addProperty("code", -32601);
                err.addProperty("message", "unknown method " + method);
                reply.add("error", err);
                return reply;
            }
        }
        JsonObject reply = new JsonObject();
        reply.addProperty("jsonrpc", "2.0");
        reply.add("id", msg.get("id"));
        reply.add("result", result);
        return reply;
    }

    static JsonObject tool(String name, String description) {
        JsonObject schema = new JsonObject();
        schema.addProperty("$schema", "http://json-schema.org/draft-07/schema#");
        schema.addProperty("type", "object");
        JsonObject props = new JsonObject();
        JsonObject text = new JsonObject();
        text.addProperty("type", "string");
        props.add("text", text);
        schema.add("properties", props);
        JsonObject t = new JsonObject();
        t.addProperty("name", name);
        t.addProperty("description", description);
        t.add("inputSchema", schema);
        return t;
    }
}
