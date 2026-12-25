package com.sh3d.mcp.config;

import com.sh3d.mcp.config.McpClientConfigGenerator.ClientPreset;
import com.sh3d.mcp.protocol.JsonUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class McpClientConfigGeneratorSpecTest {

    private static final String SECRET = "SUPER-SECRET-TOKEN-DO-NOT-LEAK-98765";

    @TempDir
    Path tempDir;

    private static String generate(ClientPreset preset, int port, boolean requireToken,
                                   Path tokenPath, boolean windows) {
        return McpClientConfigGenerator.generate(preset, port, requireToken, tokenPath, windows);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(Object value) {
        assertInstanceOf(Map.class, value);
        return (Map<String, Object>) value;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> array(Object value) {
        assertInstanceOf(List.class, value);
        return (List<Object>) value;
    }

    private static Map<String, Object> root(String json) {
        return object(JsonUtil.parse(json));
    }

    private static Map<String, Object> serverEntry(String json, String rootKey) {
        Map<String, Object> servers = object(root(json).get(rootKey));
        return object(servers.get("sweethome3d"));
    }

    @Test
    void publicConstantsAndConstructorMatchTheApi() throws Exception {
        assertEquals("mcp-remote@0.14.3", McpClientConfigGenerator.MCP_REMOTE_PACKAGE);
        assertEquals("SH3D_MCP_TOKEN", McpClientConfigGenerator.TOKEN_ENV_VAR);
        assertTrue(Modifier.isFinal(McpClientConfigGenerator.class.getModifiers()));
        Constructor<McpClientConfigGenerator> constructor = McpClientConfigGenerator.class.getDeclaredConstructor();
        assertTrue(Modifier.isPrivate(constructor.getModifiers()));
    }

    @Test
    void clientPresetsHaveExactOrderNamesAndHints() {
        ClientPreset[] expected = {
            ClientPreset.GENERIC_HTTP, ClientPreset.CLAUDE_CODE, ClientPreset.CODEX_CLI,
            ClientPreset.GEMINI_CLI, ClientPreset.CURSOR, ClientPreset.VS_CODE, ClientPreset.STDIO_BRIDGE
        };
        String[] names = {
            "Generic HTTP (MCP JSON)", "Claude Code", "OpenAI Codex CLI", "Gemini CLI", "Cursor",
            "VS Code / GitHub Copilot", "Claude Desktop / stdio bridge"
        };
        String[] hints = {
            ".mcp.json", ".mcp.json", "~/.codex/config.toml", "~/.gemini/settings.json",
            "~/.cursor/mcp.json", ".vscode/mcp.json", "claude_desktop_config.json"
        };
        assertArrayEquals(expected, ClientPreset.values());
        for (int i = 0; i < expected.length; i++) {
            assertEquals(names[i], expected[i].getDisplayName());
            assertEquals(hints[i], expected[i].getConfigFileHint());
            assertEquals(expected[i].getDisplayName(), expected[i].toString());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 8080, 9877, 65535})
    void endpointUrlUsesLoopbackAndTheRequestedPort(int port) {
        assertEquals("http://127.0.0.1:" + port + "/mcp", McpClientConfigGenerator.endpointUrl(port));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1, 65536})
    void endpointUrlRejectsInvalidPorts(int port) {
        assertThrows(IllegalArgumentException.class, () -> McpClientConfigGenerator.endpointUrl(port));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1, 65536})
    void bothGenerateOverloadsRejectInvalidPorts(int port) {
        assertThrows(IllegalArgumentException.class,
            () -> McpClientConfigGenerator.generate(ClientPreset.GENERIC_HTTP, port, false));
        assertThrows(IllegalArgumentException.class,
            () -> generate(ClientPreset.GENERIC_HTTP, port, false, null, false));
    }

    @Test
    void bothGenerateOverloadsRejectNullPreset() {
        assertThrows(IllegalArgumentException.class,
            () -> McpClientConfigGenerator.generate(null, 9877, false));
        assertThrows(IllegalArgumentException.class,
            () -> generate(null, 9877, false, tempDir.resolve("sh3d-mcp.token"), false));
    }

    @Test
    void publicGenerateProducesGenericConfiguration() {
        Map<String, Object> entry = serverEntry(
            McpClientConfigGenerator.generate(ClientPreset.GENERIC_HTTP, 9877, false), "mcpServers");
        assertEquals("http://127.0.0.1:9877/mcp", entry.get("url"));
    }

    @ParameterizedTest
    @EnumSource(ClientPreset.class)
    void everyPresetEndsWithNewlineInBothTokenModes(ClientPreset preset) {
        Path tokenPath = tempDir.resolve("sh3d-mcp.token");
        for (boolean requireToken : new boolean[] {false, true}) {
            assertTrue(generate(preset, 8080, requireToken, tokenPath, false).endsWith("\n"),
                preset + ", requireToken=" + requireToken);
        }
    }

    @Test
    void genericHttpHasTheExactServerShapeAndLiteralTokenPlaceholder() {
        Path tokenPath = tempDir.resolve("sh3d-mcp.token");
        for (int port : new int[] {9877, 8080}) {
            for (boolean requireToken : new boolean[] {false, true}) {
                String json = generate(ClientPreset.GENERIC_HTTP, port, requireToken, tokenPath, false);
                Map<String, Object> root = root(json);
                assertEquals(Set.of("mcpServers"), root.keySet());
                Map<String, Object> entry = serverEntry(json, "mcpServers");
                assertEquals("http", entry.get("type"));
                assertEquals("http://127.0.0.1:" + port + "/mcp", entry.get("url"));
                if (requireToken) {
                    assertEquals("Bearer <token>", object(entry.get("headers")).get("Authorization"));
                } else {
                    assertFalse(entry.containsKey("headers"));
                }
            }
        }
    }

    @Test
    void claudeCodeWithoutTokenMatchesGenericHttpAndHasNoHelper() {
        for (int port : new int[] {9877, 8080}) {
            String json = generate(ClientPreset.CLAUDE_CODE, port, false, null, false);
            Map<String, Object> entry = serverEntry(json, "mcpServers");
            assertEquals("http", entry.get("type"));
            assertEquals("http://127.0.0.1:" + port + "/mcp", entry.get("url"));
            assertFalse(entry.containsKey("headers"));
            assertFalse(entry.containsKey("headersHelper"));
        }
    }

    @Test
    void claudeCodePosixHelperSingleQuotesEveryShellMetacharacter() throws Exception {
        Path tokenPath = tempDir.resolve("$HOME `id` \"double\" 'single' \\folder token");
        Files.write(tokenPath, SECRET.getBytes(StandardCharsets.UTF_8));
        String absolute = tokenPath.toAbsolutePath().toString();
        String json = generate(ClientPreset.CLAUDE_CODE, 8080, true, tokenPath, false);
        String helper = (String) serverEntry(json, "mcpServers").get("headersHelper");
        String escaped = absolute.replace("'", "'\\''");
        assertEquals("t=$(cat '" + escaped
            + "') && t=$(printf '%s' \"$t\" | tr -d ' \\t\\r\\n') && [ -n \"$t\" ] && printf '{\"Authorization\":\"Bearer %s\"}' \"$t\"", helper);
        assertTrue(helper.contains("$HOME"));
        assertTrue(helper.contains("`id`"));
        assertTrue(helper.contains("\"double\""));
        assertTrue(helper.contains("'\\''"));

        assumeTrue(Files.isExecutable(Paths.get("/bin/sh")), "/bin/sh is not available");
        Process success = new ProcessBuilder("sh", "-c", helper).start();
        String stdout = new String(success.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        String stderr = new String(success.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, success.waitFor(), stderr);
        assertEquals("{\"Authorization\":\"Bearer " + SECRET + "\"}", stdout);

        Path missing = tempDir.resolve("missing.token");
        Path empty = tempDir.resolve("empty.token");
        Path whitespace = tempDir.resolve("whitespace.token");
        Files.write(empty, new byte[0]);
        Files.write(whitespace, "\n\r\n".getBytes(StandardCharsets.UTF_8));
        for (Path invalid : new Path[] {missing, empty, whitespace}) {
            String invalidJson = generate(ClientPreset.CLAUDE_CODE, 8080, true, invalid, false);
            String invalidHelper = (String) serverEntry(invalidJson, "mcpServers").get("headersHelper");
            Process failure = new ProcessBuilder("sh", "-c", invalidHelper).start();
            String failureOutput = new String(failure.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertNotEquals(0, failure.waitFor(), invalid.toString());
            assertEquals("", failureOutput, invalid.toString());
        }
    }

    @Test
    void claudeCodeWindowsHelperUsesLiteralPathAndDoublesSingleQuotes() {
        Path tokenPath = Paths.get("C:\\Users\\John Doe\\[brackets]\\O'Brien $HOME\\sh3d-mcp.token");
        String absolute = tokenPath.toAbsolutePath().toString();
        String json = generate(ClientPreset.CLAUDE_CODE, 9877, true, tokenPath, true);
        String helper = (String) serverEntry(json, "mcpServers").get("headersHelper");
        String escaped = absolute.replace("'", "''");
        assertEquals("powershell -NoProfile -Command \"$ErrorActionPreference='Stop'; "
            + "$t=(Get-Content -Raw -LiteralPath '" + escaped
            + "').Trim(); if(-not $t){exit 1}; ConvertTo-Json -Compress @{Authorization='Bearer '+$t}\"", helper);
        assertTrue(helper.contains("-LiteralPath"));
        assertTrue(helper.contains("[brackets]"));
        assertTrue(helper.contains("O''Brien"));
    }

    @Test
    void claudeCodeWindowsHelperEscapesUnicodeSmartSingleQuotes() {
        String absolute = "C:\\Users\\\u2018left\u2019right\u201Abelow\u201Bhigh\\sh3d-mcp.token";
        Path tokenPath = mock(Path.class);
        when(tokenPath.toAbsolutePath()).thenReturn(tokenPath);
        when(tokenPath.toString()).thenReturn(absolute);
        String json = generate(ClientPreset.CLAUDE_CODE, 9877, true, tokenPath, true);
        String helper = (String) serverEntry(json, "mcpServers").get("headersHelper");
        String escaped = absolute.replace("'", "''")
            .replace("\u2018", "\u2018\u2018")
            .replace("\u2019", "\u2019\u2019")
            .replace("\u201A", "\u201A\u201A")
            .replace("\u201B", "\u201B\u201B");
        assertEquals("powershell -NoProfile -Command \"$ErrorActionPreference='Stop'; "
            + "$t=(Get-Content -Raw -LiteralPath '" + escaped
            + "').Trim(); if(-not $t){exit 1}; ConvertTo-Json -Compress @{Authorization='Bearer '+$t}\"", helper);
        assertTrue(helper.contains("\u2018\u2018"));
        assertTrue(helper.contains("\u2019\u2019"));
        assertTrue(helper.contains("\u201A\u201A"));
        assertTrue(helper.contains("\u201B\u201B"));
    }

    @Test
    void claudeCodeWindowsHelperEliminatesPercentAndDoubleQuoteFromCommand() {
        String percentHelper = windowsHelperForAbsolutePath(
            "C:\\Users\\%CMDCMDLINE%\\%TEMP%\\sh3d-mcp.token");
        String quoteHelper = windowsHelperForAbsolutePath(
            "C:\\Users\\John \"quoted\" Doe\\sh3d-mcp.token");

        for (String helper : new String[] {percentHelper, quoteHelper}) {
            assertFalse(helper.contains("%"), helper);
            int command = helper.indexOf("-Command \"");
            assertTrue(command >= 0, helper);
            int contentStart = command + "-Command \"".length();
            int contentEnd = helper.lastIndexOf('"');
            assertTrue(contentEnd > contentStart, helper);
            assertFalse(helper.substring(contentStart, contentEnd).contains("\""), helper);
            assertTrue(helper.contains("-LiteralPath ("), helper);
        }
        assertTrue(percentHelper.contains("[char]37"), percentHelper);
        assertTrue(quoteHelper.contains("[char]34"), quoteHelper);
    }

    private static String windowsHelperForAbsolutePath(String absolute) {
        Path tokenPath = mock(Path.class);
        when(tokenPath.toAbsolutePath()).thenReturn(tokenPath);
        when(tokenPath.toString()).thenReturn(absolute);
        String json = generate(ClientPreset.CLAUDE_CODE, 9877, true, tokenPath, true);
        return (String) serverEntry(json, "mcpServers").get("headersHelper");
    }

    @ParameterizedTest
    @ValueSource(strings = {"\n", "\r", "\0"})
    void claudeCodeRejectsControlCharactersInTokenPath(String control) {
        Path tokenPath = mock(Path.class);
        when(tokenPath.toAbsolutePath()).thenReturn(tokenPath);
        when(tokenPath.toString()).thenReturn("sh3d-mcp" + control + ".token");
        assertThrows(IllegalArgumentException.class,
            () -> generate(ClientPreset.CLAUDE_CODE, 9877, true, tokenPath, false));
    }

    @Test
    void claudeCodeRequiresTokenPathOnlyWhenTokenIsEnabled() {
        IllegalStateException error = assertThrows(IllegalStateException.class,
            () -> generate(ClientPreset.CLAUDE_CODE, 9877, true, null, false));
        assertEquals("Token path is not configured", error.getMessage());
    }

    @Test
    void codexCliProducesTomlWithOptionalEnvironmentVariable() {
        Path tokenPath = tempDir.resolve("sh3d-mcp.token");
        for (int port : new int[] {9877, 8080}) {
            String prefix = "[mcp_servers.sweethome3d]\nurl = \"http://127.0.0.1:" + port + "/mcp\"\n";
            String withoutToken = generate(ClientPreset.CODEX_CLI, port, false, tokenPath, false);
            assertEquals(prefix, withoutToken);
            assertThrows(IllegalArgumentException.class, () -> JsonUtil.parse(withoutToken));
            assertFalse(withoutToken.contains("bearer_token_env_var"));

            String withToken = generate(ClientPreset.CODEX_CLI, port, true, tokenPath, false);
            assertEquals(prefix + "bearer_token_env_var = \"SH3D_MCP_TOKEN\"\n", withToken);
            assertThrows(IllegalArgumentException.class, () -> JsonUtil.parse(withToken));
        }
    }

    @Test
    void geminiUsesHttpUrlAndEnvironmentVariableReference() {
        Path tokenPath = tempDir.resolve("sh3d-mcp.token");
        for (int port : new int[] {9877, 8080}) {
            for (boolean requireToken : new boolean[] {false, true}) {
                String json = generate(ClientPreset.GEMINI_CLI, port, requireToken, tokenPath, false);
                Map<String, Object> entry = serverEntry(json, "mcpServers");
                assertEquals("http://127.0.0.1:" + port + "/mcp", entry.get("httpUrl"));
                assertFalse(entry.containsKey("url"));
                if (requireToken) {
                    assertEquals("Bearer $SH3D_MCP_TOKEN", object(entry.get("headers")).get("Authorization"));
                } else {
                    assertFalse(entry.containsKey("headers"));
                }
            }
        }
    }

    @Test
    void cursorUsesUrlAndEnvironmentInterpolation() {
        Path tokenPath = tempDir.resolve("sh3d-mcp.token");
        for (int port : new int[] {9877, 8080}) {
            for (boolean requireToken : new boolean[] {false, true}) {
                String json = generate(ClientPreset.CURSOR, port, requireToken, tokenPath, false);
                Map<String, Object> entry = serverEntry(json, "mcpServers");
                assertEquals("http://127.0.0.1:" + port + "/mcp", entry.get("url"));
                if (requireToken) {
                    assertEquals("Bearer ${env:SH3D_MCP_TOKEN}",
                        object(entry.get("headers")).get("Authorization"));
                } else {
                    assertFalse(entry.containsKey("headers"));
                }
            }
        }
    }

    @Test
    void vsCodeUsesServersAndSecurePromptInput() {
        Path tokenPath = tempDir.resolve("sh3d-mcp.token");
        for (int port : new int[] {9877, 8080}) {
            String withoutToken = generate(ClientPreset.VS_CODE, port, false, tokenPath, false);
            Map<String, Object> rootWithoutToken = root(withoutToken);
            assertTrue(rootWithoutToken.containsKey("servers"));
            assertFalse(rootWithoutToken.containsKey("mcpServers"));
            assertFalse(rootWithoutToken.containsKey("inputs"));
            Map<String, Object> entry = serverEntry(withoutToken, "servers");
            assertEquals("http", entry.get("type"));
            assertEquals("http://127.0.0.1:" + port + "/mcp", entry.get("url"));

            String withToken = generate(ClientPreset.VS_CODE, port, true, tokenPath, false);
            Map<String, Object> rootWithToken = root(withToken);
            assertTrue(rootWithToken.containsKey("servers"));
            assertFalse(rootWithToken.containsKey("mcpServers"));
            List<Object> inputs = array(rootWithToken.get("inputs"));
            assertEquals(1, inputs.size());
            Map<String, Object> input = object(inputs.get(0));
            assertEquals("promptString", input.get("type"));
            assertEquals("sh3d-mcp-token", input.get("id"));
            assertEquals("Sweet Home 3D MCP bearer token", input.get("description"));
            assertEquals(Boolean.TRUE, input.get("password"));
            assertEquals("Bearer ${input:sh3d-mcp-token}",
                object(serverEntry(withToken, "servers").get("headers")).get("Authorization"));
        }
    }

    @Test
    void stdioBridgePinsRemoteAndUsesOnlyAHeaderFilePath() {
        Path tokenPath = tempDir.resolve("sh3d-mcp.token");
        for (int port : new int[] {9877, 8080}) {
            String withoutToken = generate(ClientPreset.STDIO_BRIDGE, port, false, tokenPath, false);
            Map<String, Object> entry = serverEntry(withoutToken, "mcpServers");
            assertEquals("npx", entry.get("command"));
            assertEquals(List.of("-y", "mcp-remote@0.14.3", "http://127.0.0.1:" + port + "/mcp"),
                array(entry.get("args")));
            assertFalse(withoutToken.contains("--header-file"));

            String withToken = generate(ClientPreset.STDIO_BRIDGE, port, true, tokenPath, false);
            List<Object> args = array(serverEntry(withToken, "mcpServers").get("args"));
            String headersPath = AuthTokenStore.headersPathFor(tokenPath).toAbsolutePath().toString();
            assertEquals(List.of("-y", "mcp-remote@0.14.3", "http://127.0.0.1:" + port + "/mcp",
                "--header-file", headersPath), args);
            assertTrue(Paths.get(headersPath).isAbsolute());
            assertTrue(headersPath.endsWith("sh3d-mcp.token.headers"));
            assertFalse(withToken.contains("Bearer"));
        }
    }

    @Test
    void stdioBridgeRequiresTokenPathWhenTokenIsEnabled() {
        IllegalStateException error = assertThrows(IllegalStateException.class,
            () -> generate(ClientPreset.STDIO_BRIDGE, 9877, true, null, false));
        assertEquals("Token path is not configured", error.getMessage());
    }

    @Test
    void realTokenSecretNeverAppearsInAnyPresetOrMode() throws Exception {
        Path tokenPath = tempDir.resolve("sh3d-mcp.token");
        Files.write(tokenPath, SECRET.getBytes(StandardCharsets.UTF_8));
        for (ClientPreset preset : ClientPreset.values()) {
            for (boolean requireToken : new boolean[] {false, true}) {
                String output = generate(preset, 8080, requireToken, tokenPath, false);
                assertFalse(output.contains(SECRET), preset + ", requireToken=" + requireToken);
            }
        }
    }

    @Test
    void publicApiRequiresAnExplicitTokenModeAndHasNoFileWritingMethods() {
        for (Method method : McpClientConfigGenerator.class.getMethods()) {
            if (method.getDeclaringClass() != McpClientConfigGenerator.class) {
                continue;
            }
            if (method.getName().equals("generate")) {
                assertTrue(List.of(method.getParameterTypes()).contains(boolean.class),
                    "generate overload without requireToken: " + method);
            }
            assertFalse(Set.of("configure", "write", "resolveConfigPath").contains(method.getName()),
                "forbidden public method: " + method);
        }
    }

    @Test
    void legacyDesktopConfiguratorIsAbsent() {
        assertThrows(ClassNotFoundException.class,
            () -> Class.forName("com.sh3d.mcp.config.ClaudeDesktopConfigurator"));
    }

    @Test
    void shippedExampleIsSafeGenericHttpJson() throws Exception {
        Path example = Paths.get(System.getProperty("user.dir"), ".mcp.json.example");
        assertTrue(Files.isRegularFile(example), "missing " + example);
        String json = new String(Files.readAllBytes(example), StandardCharsets.UTF_8);
        assertTrue(json.contains("http://127.0.0.1:9877/mcp"));
        assertNotNull(JsonUtil.parse(json));
        assertFalse(json.contains("Bearer"));
        assertFalse(json.contains("headersHelper"));
        assertFalse(json.contains("--header-file"));
        assertFalse(json.contains("sh3d-mcp.token"));
    }
}
