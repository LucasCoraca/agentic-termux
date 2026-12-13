package com.termux.agent.core.cli;

import com.google.gson.JsonObject;
import com.termux.agent.core.AgentEngine;
import com.termux.agent.core.AgentListener;
import com.termux.agent.core.config.AgentConfig;
import com.termux.agent.core.llm.OpenAiClient;
import com.termux.agent.core.permission.AlwaysAllowPermission;
import com.termux.agent.core.tool.ListTool;
import com.termux.agent.core.tool.ProcessCommandRunner;
import com.termux.agent.core.tool.ReadTool;
import com.termux.agent.core.tool.ShellTool;
import com.termux.agent.core.tool.ToolRegistry;
import com.termux.agent.core.tool.WriteTool;
import java.io.File;
import java.io.PrintStream;
import okhttp3.OkHttpClient;

public final class AgentCli {

    private AgentCli() {
    }

    public static void main(String[] args) throws Exception {
        String prompt = args.length > 0 ? String.join(" ", args) : "Run `uname -a` and tell me the kernel version.";
        String baseUrl = env("AGENT_BASE_URL", "http://127.0.0.1:8080/v1");
        String model = env("AGENT_MODEL", "Qwen3.8-27B-coding");
        String apiKey = env("AGENT_API_KEY", "");
        String workingDir = env("AGENT_WORKDIR", "/tmp/opencode/agent-sandbox");
        boolean thinking = Boolean.parseBoolean(env("AGENT_THINKING", "false"));

        File dir = new File(workingDir);
        if (!dir.exists() && !dir.mkdirs()) {
            throw new IllegalStateException("cannot create working dir: " + workingDir);
        }

        JsonObject extraBody = new JsonObject();
        JsonObject chatTemplate = new JsonObject();
        chatTemplate.addProperty("enable_thinking", thinking);
        extraBody.add("chat_template_kwargs", chatTemplate);

        AgentConfig config = AgentConfig.builder()
                .baseUrl(baseUrl)
                .apiKey(apiKey)
                .model(model)
                .systemPrompt("You are an AI assistant running on a Linux shell. Use tools when they help complete the user request. Be concise.")
                .workingDir(workingDir)
                .temperature(0.2)
                .extraBody(extraBody)
                .build();

        ToolRegistry registry = new ToolRegistry();
        registry.add(new ShellTool());
        registry.add(new ReadTool());
        registry.add(new WriteTool());
        registry.add(new ListTool());
        registry.add(new com.termux.agent.core.tool.AgentTool());
        registry.add(new com.termux.agent.core.tool.SubAgentsTool());
        registry.add(new com.termux.agent.core.tool.SecretsTool());

        OkHttpClient httpClient = new OkHttpClient();
        AgentEngine engine = new AgentEngine(
                config,
                new OpenAiClient(httpClient, config),
                registry,
                new ProcessCommandRunner(),
                new AlwaysAllowPermission());

        engine.setSecrets(consoleSecrets());

        PrintStream out = System.out;
        final boolean[] inThinking = {false};
        AgentListener listener = new AgentListener() {
            @Override
            public void onStep(int step) {
                out.println();
                out.println("[step " + step + "]");
                out.flush();
            }

            @Override
            public void onReasoningDelta(String delta) {
                if (!inThinking[0]) {
                    out.print("[thinking] ");
                    inThinking[0] = true;
                }
                out.print(delta);
                out.flush();
            }

            @Override
            public void onAssistantTextDelta(String delta) {
                if (inThinking[0]) {
                    out.println();
                    inThinking[0] = false;
                }
                out.print(delta);
                out.flush();
            }

            @Override
            public void onToolCallStart(String id, String name) {
                out.println();
                out.println("[tool] " + name + " (" + id + ")");
                out.flush();
            }

            @Override
            public void onToolCallArgsComplete(String id, String toolName, String toolArgs) {
                out.println("[args] " + toolName + " " + toolArgs);
                out.flush();
            }

            @Override
            public void onCommandOutput(String toolCallId, String toolName, String delta) {
                out.print(delta);
                out.flush();
            }

            @Override
            public void onCommandErrorOutput(String toolCallId, String toolName, String delta) {
                out.print(delta);
                out.flush();
            }

            @Override
            public void onToolResult(String toolCallId, String toolName, String result) {
                out.println();
                out.println("[result] " + toolName + " -> " + truncate(result, 800));
                out.flush();
            }

            @Override
            public void onLoopDetected(String stage, String toolName) {
                out.println();
                out.println("[loop " + stage + "] " + toolName);
                out.flush();
            }

            @Override
            public void onError(Throwable error) {
                out.println();
                out.println("[error] " + error);
                error.printStackTrace(out);
                out.flush();
            }

            @Override
            public void onComplete(String finalContent) {
                out.println();
                out.println("[done]");
                out.flush();
            }
        };

        long start = System.currentTimeMillis();
        try {
            engine.run(prompt, listener);
        } finally {
            long elapsed = System.currentTimeMillis() - start;
            out.println("[elapsed " + (elapsed / 1000) + "s]");
            out.flush();
        }
    }

    private static String env(String key, String fallback) {
        String value = System.getenv(key);
        return value == null || value.isEmpty() ? fallback : value;
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return "";
        }
        String flat = value.replace('\n', ' ');
        return flat.length() <= max ? flat : flat.substring(0, max) + "...";
    }

    /**
     * Secrets kept in memory for this run: those given as AGENT_CLI_SECRET_NAME environment
     * variables, and those typed at the terminal when the agent asks.
     */
    private static com.termux.agent.core.tool.SecretStore consoleSecrets() {
        final java.util.Map<String, String> values = new java.util.concurrent.ConcurrentHashMap<>();
        for (java.util.Map.Entry<String, String> entry : System.getenv().entrySet()) {
            if (entry.getKey().startsWith("AGENT_CLI_SECRET_") && !entry.getValue().isEmpty()) {
                values.put(entry.getKey().substring("AGENT_CLI_SECRET_".length()), entry.getValue());
            }
        }
        return new com.termux.agent.core.tool.SecretStore() {
            @Override
            public java.util.Map<String, String> list() {
                java.util.Map<String, String> names = new java.util.TreeMap<>();
                for (String name : values.keySet()) {
                    names.put(name, "");
                }
                return names;
            }

            @Override
            public String get(String name) {
                return values.get(name);
            }

            @Override
            public boolean request(String name, String description, String reason, boolean withLogin) {
                java.io.Console console = System.console();
                if (console == null) {
                    return false;
                }
                char[] typed = console.readPassword("%nThe agent asks for %s%s%nEnter it (empty to decline): ",
                        name, description == null || description.isEmpty() ? "" : " (" + description + ")");
                if (typed == null || typed.length == 0) {
                    return false;
                }
                values.put(name, new String(typed));
                return true;
            }
        };
    }
}
