package com.termux.agent.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.termux.agent.core.config.AgentConfig;
import com.termux.agent.core.llm.LlmRequest;
import com.termux.agent.core.llm.LlmResponse;
import com.termux.agent.core.message.Message;
import com.termux.agent.core.message.ToolCall;
import com.termux.agent.core.tool.ProcessCommandRunner;
import com.termux.agent.core.tool.SecretStore;
import com.termux.agent.core.tool.Secrets;
import com.termux.agent.core.tool.SecretsTool;
import com.termux.agent.core.tool.ShellTool;
import com.termux.agent.core.tool.Tool;
import com.termux.agent.core.tool.ToolContext;
import com.termux.agent.core.tool.ToolRegistry;
import com.termux.agent.core.tool.ToolSpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** The agent uses a secret by name: the value reaches the tool and never the model. */
@Timeout(30)
class SecretsTest {

    /** Secrets in memory; a request is answered with {@link #answer} (null: the user declines). */
    private static final class MemoryStore implements SecretStore {
        final Map<String, String> values = new TreeMap<>();
        final List<String> requests = new ArrayList<>();
        final Map<String, String> notes = new TreeMap<>();
        String answer;

        MemoryStore put(String name, String value) {
            values.put(name, value);
            return this;
        }

        @Override
        public Map<String, String> list() {
            Map<String, String> names = new TreeMap<>();
            for (String name : values.keySet()) {
                names.put(name, notes.containsKey(name) ? notes.get(name) : "note for " + name);
            }
            return names;
        }

        @Override
        public String get(String name) {
            return values.get(name);
        }

        final Map<String, String> logins = new TreeMap<>();
        String loginAnswer;

        @Override
        public String login(String name) {
            return logins.get(name);
        }

        @Override
        public boolean request(String name, String description, String reason, boolean withLogin) {
            requests.add(name + "|" + description + "|" + reason + (withLogin ? "|login" : ""));
            if (answer == null) {
                return false;
            }
            values.put(name, answer);
            notes.put(name, description);
            if (withLogin && loginAnswer != null) {
                logins.put(name, loginAnswer);
            }
            return true;
        }
    }

    /** Records the arguments it was really run with. */
    private static final class TypeTool implements Tool {
        final List<String> typed = new ArrayList<>();

        @Override
        public ToolSpec spec() {
            return new ToolSpec("type", "type", null);
        }

        @Override
        public String execute(JsonObject args, ToolContext context) {
            typed.add(args.get("text").getAsString());
            return "typed " + args.get("text").getAsString() + " into the field";
        }
    }

    private static LlmResponse call(String name, String args) {
        return new LlmResponse("", Collections.singletonList(new ToolCall("c" + System.nanoTime(), name, args)), "tool_calls", 0, 0);
    }

    private static LlmResponse say(String text) {
        return new LlmResponse(text, Collections.emptyList(), "stop", 1, 1);
    }

    /** Everything the model was sent, as one string. */
    private static String seenByModel(FakeLlmClient llm) {
        StringBuilder sb = new StringBuilder();
        for (LlmRequest request : llm.requests()) {
            for (Message message : request.messages()) {
                sb.append(message.content()).append('\n');
            }
        }
        return sb.toString();
    }

    private static AgentEngine engine(FakeLlmClient llm, SecretStore store, Tool... tools) {
        ToolRegistry registry = new ToolRegistry();
        registry.add(new ShellTool());
        registry.add(new SecretsTool());
        for (Tool tool : tools) {
            registry.add(tool);
        }
        AgentEngine engine = new AgentEngine(AgentConfig.builder().maxSteps(8).build(), llm, registry,
                new ProcessCommandRunner(), null);
        engine.setSecrets(store);
        return engine;
    }

    @Test
    void namesAreNormalized() {
        assertEquals("GITHUB_TOKEN", Secrets.normalize(" github-token "));
        assertEquals(null, Secrets.normalize(" -- "));
        assertEquals(Arrays.asList("A", "B_C"), Secrets.used("{\"x\":\"{{secret:a}} {{ secret:b-c }} {{secret:A}}\"}"));
    }

    @Test
    void valueIsFilledInDeepInTheArguments() {
        MemoryStore store = new MemoryStore().put("PW", "s3cr3t-value");
        JsonObject args = JsonParser.parseString("{\"a\":[\"x {{secret:PW}}\"],\"b\":{\"c\":\"{{secret:pw}}\"},\"n\":3}").getAsJsonObject();
        JsonObject filled = Secrets.resolve(args, store);
        assertEquals("x s3cr3t-value", filled.getAsJsonArray("a").get(0).getAsString());
        assertEquals("s3cr3t-value", filled.getAsJsonObject("b").get("c").getAsString());
        assertEquals(3, filled.get("n").getAsInt());
        assertTrue(args.toString().contains("{{secret:PW}}"), "the original is left alone");
    }

    @Test
    void anUnknownSecretIsAnErrorThatSaysWhatToDo() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> Secrets.resolve(JsonParser.parseString("{\"a\":\"{{secret:NOPE}}\"}").getAsJsonObject(), new MemoryStore()));
        assertTrue(e.getMessage().contains("NOPE") && e.getMessage().contains("request"), e.getMessage());
    }

    @Test
    void redactionHidesValuesLongestFirstAndSkipsShortOnes() {
        MemoryStore store = new MemoryStore().put("LONG", "abcdefgh").put("PART", "abcd").put("PIN", "12");
        assertEquals("x {{secret:LONG}} y {{secret:PART}} 12", Secrets.redact("x abcdefgh y abcd 12", store));
    }

    @Test
    void shellGetsTheValueAndTheModelDoesNot() {
        // Quotes, spaces, a dollar and a backtick: none of it may be read as shell text.
        String value = "pa ss'w\"or$d`x`;echo INJECTED";
        MemoryStore store = new MemoryStore().put("SITE_PASSWORD", value);
        FakeLlmClient llm = new FakeLlmClient()
                .enqueue(call("shell", "{\"command\":\"printf '%s' \\\"user:{{secret:SITE_PASSWORD}}\\\" | wc -c; printf '%s\\\\n' \\\"{{secret:SITE_PASSWORD}}\\\"\"}"))
                .enqueue(say("done"));
        List<String> streamed = new ArrayList<>();
        List<String> results = new ArrayList<>();
        engine(llm, store).run("log in", new AgentListener() {
            @Override
            public void onCommandOutput(String toolCallId, String toolName, String delta) {
                streamed.add(delta);
            }

            @Override
            public void onToolResult(String toolCallId, String toolName, String result) {
                results.add(result);
            }
        });
        String result = results.get(0);
        assertTrue(result.contains("exit_code: 0"), result);
        // The command saw the whole value: "user:" plus the value, counted in bytes.
        assertTrue(result.contains(String.valueOf(5 + value.length())), result);
        assertTrue(result.contains("{{secret:SITE_PASSWORD}}"), result);
        assertFalse(result.contains("INJECTED"), "the value was not run as a command: " + result);
        assertFalse(result.contains(value), result);
        assertFalse(String.join("", streamed).contains(value), "the live output is hidden too");
        assertFalse(seenByModel(llm).contains(value), "the model never sees the value");
    }

    @Test
    void otherToolsGetTheValueAndTheirResultIsHidden() {
        MemoryStore store = new MemoryStore().put("PW", "hunter2-long");
        TypeTool type = new TypeTool();
        FakeLlmClient llm = new FakeLlmClient()
                .enqueue(call("type", "{\"text\":\"{{secret:PW}}\"}"))
                .enqueue(say("done"));
        engine(llm, store, type).run("log in", null);
        assertEquals(Collections.singletonList("hunter2-long"), type.typed);
        String seen = seenByModel(llm);
        assertFalse(seen.contains("hunter2-long"), seen);
        assertTrue(seen.contains("typed {{secret:PW}} into the field"), seen);
        assertTrue(seen.contains(AgentEngine.SECRET_HIDDEN_NOTE), "the model is told why it sees a placeholder");
    }

    @Test
    void aMissingSecretIsReportedAndTheToolDoesNotRun() {
        TypeTool type = new TypeTool();
        FakeLlmClient llm = new FakeLlmClient()
                .enqueue(call("type", "{\"text\":\"{{secret:PW}}\"}"))
                .enqueue(say("done"));
        engine(llm, new MemoryStore(), type).run("log in", null);
        assertTrue(type.typed.isEmpty());
        assertTrue(seenByModel(llm).contains("no saved secret named PW"));
    }

    @Test
    void theAgentAsksTheUserThenUsesWhatTheyEntered() {
        MemoryStore store = new MemoryStore();
        store.answer = "typed-by-user";
        TypeTool type = new TypeTool();
        FakeLlmClient llm = new FakeLlmClient()
                .enqueue(call("secrets", "{\"action\":\"request\",\"name\":\"site password\",\"description\":\"example.com account\",\"reason\":\"to log in\"}"))
                .enqueue(call("type", "{\"text\":\"{{secret:SITE_PASSWORD}}\"}"))
                .enqueue(call("secrets", "{\"action\":\"list\"}"))
                .enqueue(say("done"));
        engine(llm, store, type).run("log in", null);
        assertEquals(Collections.singletonList("SITE_PASSWORD|example.com account|to log in"), store.requests);
        assertEquals(Collections.singletonList("typed-by-user"), type.typed);
        String seen = seenByModel(llm);
        assertFalse(seen.contains("typed-by-user"), seen);
        assertTrue(seen.contains("Use the value as {{secret:SITE_PASSWORD}}"), seen);
        assertTrue(seen.contains("- SITE_PASSWORD: example.com account"), seen);
    }

    @Test
    void aLoginRequestTellsTheLoginNameButNotThePassword() {
        MemoryStore store = new MemoryStore();
        store.answer = "the-password";
        store.loginAnswer = "me@example.com";
        FakeLlmClient llm = new FakeLlmClient()
                .enqueue(call("secrets", "{\"action\":\"request\",\"name\":\"SHOP\",\"description\":\"shop.example account\",\"reason\":\"to sign in\",\"login\":true}"))
                .enqueue(call("secrets", "{\"action\":\"list\"}"))
                .enqueue(say("done"));
        engine(llm, store).run("log in", null);
        assertEquals(Collections.singletonList("SHOP|shop.example account|to sign in|login"), store.requests);
        String seen = seenByModel(llm);
        assertTrue(seen.contains("The login name is me@example.com (not hidden). Use the password as {{secret:SHOP}}."), seen);
        assertTrue(seen.contains("(login name: me@example.com)"), seen);
        assertFalse(seen.contains("the-password"), seen);
    }

    @Test
    void aRequestNeedsADescriptionToFindTheSecretByLater() {
        MemoryStore store = new MemoryStore();
        store.answer = "x-value";
        FakeLlmClient llm = new FakeLlmClient()
                .enqueue(call("secrets", "{\"action\":\"request\",\"name\":\"PW\",\"reason\":\"need it\"}"))
                .enqueue(say("done"));
        engine(llm, store).run("log in", null);
        assertTrue(store.requests.isEmpty(), "the user is not asked before there is a description");
        assertTrue(seenByModel(llm).contains("give a description of what PW is for"));
    }

    @Test
    void searchFindsASavedSecretByItsDescriptionNameOrLogin() {
        MemoryStore store = new MemoryStore().put("GH", "v1-value").put("SHOP_ACCOUNT", "v2-value").put("WIFI", "v3-value");
        store.notes.put("GH", "GitHub account, github.com sign-in");
        store.notes.put("SHOP_ACCOUNT", "Corner shop web store, shop.example");
        store.notes.put("WIFI", "Home network");
        store.logins.put("SHOP_ACCOUNT", "me@example.com");
        FakeLlmClient llm = new FakeLlmClient()
                .enqueue(call("secrets", "{\"action\":\"search\",\"query\":\"github.com login\"}"))
                .enqueue(call("secrets", "{\"action\":\"search\",\"query\":\"me@example.com\"}"))
                .enqueue(call("secrets", "{\"action\":\"search\",\"query\":\"bank\"}"))
                .enqueue(say("done"));
        engine(llm, store).run("log in", null);
        List<Message> last = llm.requests().get(llm.requests().size() - 1).messages();
        String byDescription = last.get(last.size() - 5).content();
        String byLogin = last.get(last.size() - 3).content();
        String none = last.get(last.size() - 1).content();
        assertTrue(byDescription.contains("- GH: GitHub account") && !byDescription.contains("WIFI"), byDescription);
        assertTrue(byLogin.contains("- SHOP_ACCOUNT") && byLogin.contains("(login name: me@example.com)"), byLogin);
        assertTrue(none.contains("No saved secret matches \"bank\"") && none.contains("request"), none);
        assertFalse(seenByModel(llm).contains("v1-value"));
    }

    @Test
    void aDeclinedRequestSaysSo() {
        MemoryStore store = new MemoryStore();
        FakeLlmClient llm = new FakeLlmClient()
                .enqueue(call("secrets", "{\"action\":\"request\",\"name\":\"PW\",\"description\":\"d\",\"reason\":\"r\"}"))
                .enqueue(say("done"));
        engine(llm, store).run("log in", null);
        assertTrue(seenByModel(llm).contains("The user did not enter PW"));
    }

    @Test
    void aSubAgentKeepsThePlaceholderAndFillsItInItself() {
        MemoryStore store = new MemoryStore().put("PW", "sub-agent-secret");
        TypeTool type = new TypeTool();
        ToolRegistry registry = new ToolRegistry();
        registry.add(new com.termux.agent.core.tool.AgentTool());
        registry.add(type);
        FakeLlmClient llm = new FakeLlmClient()
                .enqueue(call("agent", "{\"description\":\"log in\",\"prompt\":\"Type {{secret:PW}} into the field.\"}"))
                .enqueue(call("type", "{\"text\":\"{{secret:PW}}\"}"))
                .enqueue(say("typed it"))
                .enqueue(say("done"));
        AgentEngine engine = new AgentEngine(AgentConfig.builder().maxSteps(8).build(), llm, registry, null, null);
        engine.setSecrets(store);
        engine.run("log in", null);
        assertEquals(Collections.singletonList("sub-agent-secret"), type.typed);
        assertFalse(seenByModel(llm).contains("sub-agent-secret"));
    }
}
