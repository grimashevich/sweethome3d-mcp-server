package com.sh3d.mcp.config;

import com.sh3d.mcp.protocol.JsonUtil;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Строит текст конфигурации MCP-клиента в памяти. Файлы клиентов не создаёт и не изменяет.
 */
public final class McpClientConfigGenerator {

    public static final String MCP_REMOTE_PACKAGE = "mcp-remote@0.14.3";
    public static final String TOKEN_ENV_VAR = "SH3D_MCP_TOKEN";

    private McpClientConfigGenerator() {
    }

    public enum ClientPreset {
        GENERIC_HTTP("Generic HTTP (MCP JSON)", ".mcp.json"),
        CLAUDE_CODE("Claude Code", ".mcp.json"),
        CODEX_CLI("OpenAI Codex CLI", "~/.codex/config.toml"),
        GEMINI_CLI("Gemini CLI", "~/.gemini/settings.json"),
        CURSOR("Cursor", "~/.cursor/mcp.json"),
        VS_CODE("VS Code / GitHub Copilot", ".vscode/mcp.json"),
        STDIO_BRIDGE("Claude Desktop / stdio bridge", "claude_desktop_config.json");

        private final String displayName;
        private final String configFileHint;

        ClientPreset(String displayName, String configFileHint) {
            this.displayName = displayName;
            this.configFileHint = configFileHint;
        }

        public String getDisplayName() {
            return displayName;
        }

        public String getConfigFileHint() {
            return configFileHint;
        }

        @Override
        public String toString() {
            return getDisplayName();
        }
    }

    public static String endpointUrl(int port) {
        requirePort(port);
        return "http://127.0.0.1:" + port + "/mcp";
    }

    public static String generate(ClientPreset preset, int port, boolean requireToken) {
        return generate(preset, port, requireToken, PluginConfig.resolveTokenPath(), isWindowsOs());
    }

    static String generate(ClientPreset preset, int port, boolean requireToken, Path tokenPath, boolean windows) {
        if (preset == null) {
            throw new IllegalArgumentException("preset is required");
        }
        requirePort(port);
        String url = endpointUrl(port);
        switch (preset) {
            case GENERIC_HTTP:
                return genericHttp(url, requireToken);
            case CLAUDE_CODE:
                return claudeCode(url, requireToken, tokenPath, windows);
            case CODEX_CLI:
                return codex(url, requireToken);
            case GEMINI_CLI:
                return gemini(url, requireToken);
            case CURSOR:
                return cursor(url, requireToken);
            case VS_CODE:
                return vsCode(url, requireToken);
            case STDIO_BRIDGE:
                return stdioBridge(url, requireToken, tokenPath);
            default:
                throw new IllegalArgumentException("Unsupported preset: " + preset);
        }
    }

    private static void requirePort(int port) {
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("port out of range: " + port);
        }
    }

    private static boolean isWindowsOs() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    private static String genericHttp(String url, boolean requireToken) {
        Map<String, Object> entry = httpEntry(url);
        if (requireToken) {
            entry.put("headers", headers("Bearer <token>"));
        }
        return json(root("mcpServers", entry));
    }

    private static String claudeCode(String url, boolean requireToken, Path tokenPath, boolean windows) {
        Map<String, Object> entry = httpEntry(url);
        if (requireToken) {
            entry.put("headersHelper", headersHelper(requireTokenPath(tokenPath), windows));
        }
        return json(root("mcpServers", entry));
    }

    private static String codex(String url, boolean requireToken) {
        StringBuilder toml = new StringBuilder();
        toml.append("[mcp_servers.sweethome3d]\n");
        toml.append("url = \"").append(url).append("\"\n");
        if (requireToken) {
            toml.append("bearer_token_env_var = \"").append(TOKEN_ENV_VAR).append("\"\n");
        }
        return toml.toString();
    }

    private static String gemini(String url, boolean requireToken) {
        Map<String, Object> entry = new LinkedHashMap<String, Object>();
        entry.put("httpUrl", url);
        if (requireToken) {
            entry.put("headers", headers("Bearer $" + TOKEN_ENV_VAR));
        }
        return json(root("mcpServers", entry));
    }

    private static String cursor(String url, boolean requireToken) {
        Map<String, Object> entry = new LinkedHashMap<String, Object>();
        entry.put("url", url);
        if (requireToken) {
            entry.put("headers", headers("Bearer ${env:" + TOKEN_ENV_VAR + "}"));
        }
        return json(root("mcpServers", entry));
    }

    private static String vsCode(String url, boolean requireToken) {
        Map<String, Object> root = new LinkedHashMap<String, Object>();
        if (requireToken) {
            Map<String, Object> input = new LinkedHashMap<String, Object>();
            input.put("type", "promptString");
            input.put("id", "sh3d-mcp-token");
            input.put("description", "Sweet Home 3D MCP bearer token");
            input.put("password", Boolean.TRUE);
            List<Object> inputs = new ArrayList<Object>();
            inputs.add(input);
            root.put("inputs", inputs);
        }
        Map<String, Object> entry = httpEntry(url);
        if (requireToken) {
            entry.put("headers", headers("Bearer ${input:sh3d-mcp-token}"));
        }
        Map<String, Object> servers = new LinkedHashMap<String, Object>();
        servers.put("sweethome3d", entry);
        root.put("servers", servers);
        return json(root);
    }

    private static String stdioBridge(String url, boolean requireToken, Path tokenPath) {
        List<Object> args = new ArrayList<Object>();
        args.add("-y");
        args.add(MCP_REMOTE_PACKAGE);
        args.add(url);
        if (requireToken) {
            Path path = requireTokenPath(tokenPath);
            args.add("--header-file");
            args.add(AuthTokenStore.headersPathFor(path).toAbsolutePath().toString());
        }
        Map<String, Object> entry = new LinkedHashMap<String, Object>();
        entry.put("command", "npx");
        entry.put("args", args);
        return json(root("mcpServers", entry));
    }

    private static Map<String, Object> httpEntry(String url) {
        Map<String, Object> entry = new LinkedHashMap<String, Object>();
        entry.put("type", "http");
        entry.put("url", url);
        return entry;
    }

    private static Map<String, Object> headers(String authorization) {
        Map<String, Object> headers = new LinkedHashMap<String, Object>();
        headers.put("Authorization", authorization);
        return headers;
    }

    private static Map<String, Object> root(String serversKey, Map<String, Object> entry) {
        Map<String, Object> servers = new LinkedHashMap<String, Object>();
        servers.put("sweethome3d", entry);
        Map<String, Object> root = new LinkedHashMap<String, Object>();
        root.put(serversKey, servers);
        return root;
    }

    private static String json(Map<String, Object> value) {
        return JsonUtil.serializePretty(value);
    }

    private static Path requireTokenPath(Path tokenPath) {
        if (tokenPath == null) {
            throw new IllegalStateException("Token path is not configured");
        }
        return tokenPath;
    }

    private static String headersHelper(Path tokenPath, boolean windows) {
        String absolute = tokenPath.toAbsolutePath().toString();
        if (absolute.indexOf('\r') >= 0 || absolute.indexOf('\n') >= 0 || absolute.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("Token path contains a control character");
        }
        if (windows) {
            // cmd.exe раскрывает %VAR% и обрывает аргумент -Command на внутренней кавычке.
            return "powershell -NoProfile -Command \"$ErrorActionPreference='Stop'; "
                    + "$t=(Get-Content -Raw -LiteralPath " + windowsPowerShellPathExpression(absolute)
                    + ").Trim(); if(-not $t){exit 1}; ConvertTo-Json -Compress @{Authorization='Bearer '+$t}\"";
        }
        return "t=$(cat '" + absolute.replace("'", "'\\''")
                + "') && t=$(printf '%s' \"$t\" | tr -d ' \\t\\r\\n') && [ -n \"$t\" ] "
                + "&& printf '{\"Authorization\":\"Bearer %s\"}' \"$t\"";
    }

    /**
     * Выражение для {@code -LiteralPath}. Без {@code %} и {@code "} это одна одинарная строка.
     * Иначе путь собирается в скобках, а эти символы заменяются на {@code [char]37} и {@code [char]34}.
     */
    private static String windowsPowerShellPathExpression(String absolute) {
        if (absolute.indexOf('%') < 0 && absolute.indexOf('"') < 0) {
            return "'" + escapePowerShellSingleQuoted(absolute) + "'";
        }
        StringBuilder expression = new StringBuilder("(");
        int start = 0;
        boolean appendPlus = false;
        for (int index = 0; index <= absolute.length(); index++) {
            boolean end = index == absolute.length();
            char current = end ? '\0' : absolute.charAt(index);
            if (!end && current != '%' && current != '"') {
                continue;
            }
            if (index > start) {
                if (appendPlus) {
                    expression.append('+');
                }
                expression.append('\'')
                        .append(escapePowerShellSingleQuoted(absolute.substring(start, index)))
                        .append('\'');
                appendPlus = true;
            }
            if (!end) {
                if (appendPlus) {
                    expression.append('+');
                }
                expression.append(current == '%' ? "[char]37" : "[char]34");
                appendPlus = true;
                start = index + 1;
            }
        }
        expression.append(')');
        return expression.toString();
    }

    /** Удваивает все пять одинарных кавычек PowerShell: {@code '}, U+2018–U+201B. */
    private static String escapePowerShellSingleQuoted(String value) {
        return value.replace("'", "''")
                .replace("\u2018", "\u2018\u2018")
                .replace("\u2019", "\u2019\u2019")
                .replace("\u201A", "\u201A\u201A")
                .replace("\u201B", "\u201B\u201B");
    }
}
