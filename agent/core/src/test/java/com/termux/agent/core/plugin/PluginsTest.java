package com.termux.agent.core.plugin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpServer;
import com.termux.agent.core.mcp.McpServerConfig;
import com.termux.agent.core.tool.ProcessCommandRunner;
import com.termux.agent.core.tool.Tool;
import com.termux.agent.core.tool.ToolContext;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PluginsTest {

    private static final String MANIFEST = "{\"id\":\"demo\",\"name\":\"Demo\",\"version\":\"1.2.0\","
            + "\"description\":\"A demo.\",\"install\":\"echo setup > installed.txt\","
            + "\"config\":[{\"key\":\"TOKEN\",\"label\":\"Token\",\"type\":\"secret\",\"required\":true},"
            + "{\"key\":\"GREETING\",\"default\":\"Hello\"}],"
            + "\"shellEnv\":[\"TOKEN\"],"
            + "\"tools\":[{\"name\":\"greet\",\"description\":\"Greets.\",\"approval\":\"auto\","
            + "\"parameters\":{\"type\":\"object\",\"properties\":{\"who\":{\"type\":\"string\"}}},"
            + "\"command\":\"echo \\\"$GREETING, $ARG_WHO ($TOKEN)\\\"; cat; echo; test -f \\\"$PLUGIN_DIR/installed.txt\\\" && echo ok\"},"
            + "{\"name\":\"fail\",\"command\":\"echo bad >&2; exit 3\"}],"
            + "\"mcpServers\":{\"srv\":{\"command\":\"run-server\",\"args\":[\"--token\",\"${TOKEN}\"]}},"
            + "\"skills\":\"skills\",\"prompt\":\"Use demo wisely.\"}";

    private static Plugins plugins(Path dir) {
        return new Plugins(dir.resolve("plugins").toFile(), dir.resolve("state.json").toFile());
    }

    private static void writeLocal(Path dir, String id, String json) throws IOException {
        Path p = dir.resolve("plugins").resolve(id);
        Files.createDirectories(p);
        Files.write(p.resolve("plugin.json"), json.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void manifestValidation() {
        PluginManifest m = PluginManifest.parse(MANIFEST);
        assertEquals("demo__greet", m.toolName(m.tools.get(0)));
        assertTrue(m.tools.get(0).autoApprove);
        assertFalse(m.tools.get(1).autoApprove);
        assertEquals(PluginManifest.FieldType.SECRET, m.field("TOKEN").type);
        assertThrows(IllegalArgumentException.class, () -> PluginManifest.parse("{\"id\":\"Bad Id\"}"));
        assertThrows(IllegalArgumentException.class, () -> PluginManifest.parse("{\"id\":\"x\",\"tools\":[{\"name\":\"t\"}]}"));
        assertThrows(IllegalArgumentException.class, () -> PluginManifest.parse("{\"id\":\"x\",\"config\":[{\"key\":\"A B\"}]}"));
        assertThrows(IllegalArgumentException.class, () -> PluginManifest.parse("not json"));
    }

    @Test
    void lifecycle(@TempDir Path dir) throws Exception {
        writeLocal(dir, "demo", MANIFEST);
        Plugins plugins = plugins(dir);
        Plugins.Installed p = plugins.get("demo");
        assertNotNull(p.manifest);
        assertFalse(p.ready());
        assertEquals(1, p.missing.size());
        assertTrue(plugins.tools().isEmpty());

        ProcessCommandRunner sh = new ProcessCommandRunner();
        assertTrue(plugins.runSetup("demo", sh, null));
        assertTrue(new File(p.dir, "installed.txt").isFile());
        Map<String, String> config = new HashMap<>();
        config.put("TOKEN", "it's-secret");
        plugins.setConfig("demo", config);
        assertTrue(plugins.get("demo").ready());

        List<Tool> tools = plugins.tools();
        assertEquals(2, tools.size());
        JsonObject args = new JsonObject();
        args.addProperty("who", "Ana");
        String out = tools.get(0).execute(args, new ToolContext(dir.toString(), sh));
        assertTrue(out.startsWith("Hello, Ana (it's-secret)\n{\"who\":\"Ana\"}\nok"), out);
        String fail = tools.get(1).execute(new JsonObject(), new ToolContext(dir.toString(), sh));
        assertTrue(fail.startsWith("Error: exit code 3") && fail.contains("bad"), fail);
        assertTrue(plugins.autoApproved("demo__greet"));
        assertFalse(plugins.autoApproved("demo__fail"));
        assertFalse(plugins.autoApproved("shell"));

        List<McpServerConfig> servers = plugins.mcpServers();
        assertEquals(1, servers.size());
        assertEquals("demo", servers.get(0).name);
        assertEquals("[run-server, --token, it's-secret]", servers.get(0).command.toString());
        assertEquals("it's-secret", servers.get(0).env.get("TOKEN"));
        assertEquals(Collections.singletonMap("TOKEN", "it's-secret"), plugins.shellEnv());
        assertEquals(1, plugins.skillRoots().size());
        assertTrue(plugins.systemPrompt().contains("### Demo\nA demo.\nTools: demo__greet, demo__fail\nUse demo wisely."));

        plugins.setEnabled("demo", false);
        assertTrue(plugins.tools().isEmpty());
        assertEquals("", plugins.systemPrompt());

        plugins.remove("demo", sh, null);
        assertTrue(plugins.list().isEmpty());
        assertTrue(plugins.config("demo").isEmpty());
    }

    @Test
    void failedSetupKeepsToolsOff(@TempDir Path dir) throws Exception {
        writeLocal(dir, "broken", "{\"id\":\"broken\",\"install\":\"exit 1\",\"tools\":[{\"name\":\"t\",\"command\":\"true\"}]}");
        writeLocal(dir, "wrongid", "{\"id\":\"other\"}");
        Plugins plugins = plugins(dir);
        assertFalse(plugins.runSetup("broken", new ProcessCommandRunner(), null));
        assertEquals(Plugins.SETUP_FAILED, plugins.get("broken").setup);
        assertTrue(plugins.tools().isEmpty());
        assertNotNull(plugins.get("wrongid").error);
    }

    @Test
    void installFromRepository(@TempDir Path dir) throws Exception {
        byte[] manifest = MANIFEST.replace("1.2.0", "1.0.0").getBytes(StandardCharsets.UTF_8);
        byte[] script = "#!/bin/sh\necho hi\n".getBytes(StandardCharsets.UTF_8);
        Map<String, byte[]> files = new HashMap<>();
        files.put("/repo/demo/plugin.json", manifest);
        files.put("/repo/demo/bin/run.sh", script);
        String index = "{\"name\":\"Test repo\",\"plugins\":[{\"id\":\"demo\",\"name\":\"Demo\",\"version\":\"1.0.0\","
                + "\"icon\":\"demo/icon.png\",\"path\":\"demo\",\"files\":["
                + "{\"path\":\"plugin.json\",\"sha256\":\"" + sha(manifest) + "\"},"
                + "{\"path\":\"bin/run.sh\",\"sha256\":\"" + sha(script) + "\"}]},"
                + "{\"id\":\"evil\",\"files\":[{\"path\":\"../../etc/passwd\"}]},"
                + "{\"id\":\"badsum\",\"path\":\"demo\",\"files\":[{\"path\":\"plugin.json\",\"sha256\":\"00\"}]}]}";
        files.put("/repo/index.json", index.getBytes(StandardCharsets.UTF_8));
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            byte[] body = files.get(ex.getRequestURI().getPath());
            ex.sendResponseHeaders(body == null ? 404 : 200, body == null ? -1 : body.length);
            if (body != null) {
                try (OutputStream o = ex.getResponseBody()) {
                    o.write(body);
                }
            }
            ex.close();
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/repo/";
            OkHttpClient http = new OkHttpClient();
            PluginRepo repo = PluginRepo.fetch(http, base + "index.json");
            assertEquals("Test repo", repo.name);
            assertEquals(2, repo.plugins.size()); // the path escaping one is dropped
            PluginRepo.Entry demo = repo.plugins.get(0);
            assertEquals(base + "demo/icon.png", demo.iconUrl);

            Plugins plugins = plugins(dir);
            PluginRepo.download(http, demo, plugins, null);
            Plugins.Installed p = plugins.get("demo");
            assertEquals("1.0.0", p.manifest.version);
            assertEquals(base + "index.json", p.repo);
            assertTrue(new File(p.dir, "bin/run.sh").canExecute());
            plugins.setConfig("demo", Collections.singletonMap("TOKEN", "kept"));

            // An update replaces the files but keeps the settings; setup has to run again.
            manifestUpdate(files, base, index, manifest);
            PluginRepo.download(http, PluginRepo.fetch(http, base + "index.json").plugins.get(0), plugins, null);
            assertEquals("1.2.0", plugins.get("demo").manifest.version);
            assertEquals("kept", plugins.config("demo").get("TOKEN"));
            assertEquals("", plugins.get("demo").setup);

            IOException e = assertThrows(IOException.class, () -> PluginRepo.download(http, repo.plugins.get(1), plugins, null));
            assertTrue(e.getMessage().contains("checksum"), e.getMessage());
            assertEquals("1.2.0", plugins.get("demo").manifest.version); // untouched
        } finally {
            server.stop(0);
        }
    }

    private static void manifestUpdate(Map<String, byte[]> files, String base, String index, byte[] old) throws Exception {
        byte[] updated = MANIFEST.getBytes(StandardCharsets.UTF_8);
        files.put("/repo/demo/plugin.json", updated);
        files.put("/repo/index.json", index.replace(sha(old), sha(updated)).replace("\"version\":\"1.0.0\"", "\"version\":\"1.2.0\"")
                .getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void packagesInstallWithTheirDependencies() {
        PluginManifest m = PluginManifest.parse("{\"id\":\"p\",\"packages\":[\"curl\",\"nodejs-lts\"]}");
        assertTrue(m.hasSetup());
        String script = Plugins.packageScript(m.packages);
        assertTrue(script.startsWith("pkgs='curl nodejs-lts'\n"), script);
        assertTrue(script.contains("apt-cache depends --recurse"), script);
        assertTrue(script.contains(" $pkgs $upgrade\n"), script);
        assertEquals("", Plugins.packageScript(Collections.<String>emptyList()));
        assertThrows(IllegalArgumentException.class, () -> PluginManifest.parse("{\"id\":\"p\",\"packages\":[\"curl; rm -rf ~\"]}"));
        assertFalse(PluginManifest.parse("{\"id\":\"p\"}").hasSetup());
    }

    @Test
    void versions() {
        assertTrue(PluginRepo.compareVersions("1.10.0", "1.9.2") > 0);
        assertEquals(0, PluginRepo.compareVersions("1.0", "1.0.0"));
        assertTrue(PluginRepo.compareVersions("0.9", "1") < 0);
    }

    private static String sha(byte[] b) throws Exception {
        return PluginRepo.hex(MessageDigest.getInstance("SHA-256").digest(b));
    }
}
