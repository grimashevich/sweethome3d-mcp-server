package com.sh3d.mcp.config;

import com.sh3d.mcp.http.LogEscaper;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.function.Consumer;
import java.util.logging.Logger;

/**
 * Конфигурация плагина. Приоритет: System properties > файл > defaults.
 */
public class PluginConfig {

    private static final Logger LOG = Logger.getLogger(PluginConfig.class.getName());

    public static final String PLUGIN_VERSION = "1.3.0";

    public static final int DEFAULT_PORT = 9877;
    public static final boolean DEFAULT_AUTO_START = true;
    public static final String DEFAULT_LOG_LEVEL = "INFO";
    public static final String REQUIRE_TOKEN_PROPERTY = "sh3d.mcp.requireToken";

    private final int port;
    private final boolean autoStart;
    private final String logLevel;
    private final boolean requireToken;
    private final List<String> warnings;

    private PluginConfig(int port, boolean autoStart, String logLevel, boolean requireToken,
                         List<String> warnings) {
        this.port = port;
        this.autoStart = autoStart;
        this.logLevel = logLevel;
        this.requireToken = requireToken;
        this.warnings = Collections.unmodifiableList(new ArrayList<>(warnings));
    }

    /**
     * Загружает конфигурацию: System properties -> sh3d-mcp.properties -> defaults.
     */
    public static PluginConfig load() {
        return load(LOG::warning);
    }

    /** Позволяет отложить предупреждения до готовности файлового журнала плагина. */
    public static PluginConfig load(Consumer<String> warningHandler) {
        List<String> warnings = new ArrayList<>();
        Properties fileProps = new Properties();
        boolean unreadable = false;
        Path configPath = resolveConfigPath();
        // Только достоверное отсутствие и файла, и самой ссылки сохраняет обычные defaults без чтения.
        if (configPath != null && !Files.notExists(configPath, LinkOption.NOFOLLOW_LINKS)) {
            try (InputStream in = Files.newInputStream(configPath)) {
                fileProps.load(in);
            } catch (IOException | IllegalArgumentException e) {
                // Не используем даже целые свойства, прочитанные до сбоя.
                fileProps.clear();
                unreadable = true;
                warnings.add("Could not read configuration file '" + LogEscaper.escapeControls(configPath.toString())
                        + "'; token authentication is required unless explicitly overridden by the "
                        + REQUIRE_TOKEN_PROPERTY + " system property");
            }
        }

        int port = getInt("sh3d.mcp.port", fileProps, DEFAULT_PORT);
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException(
                    "Invalid port: " + port + " (must be 1-65535)");
        }
        boolean autoStart = getBoolean("sh3d.mcp.autoStart", fileProps, DEFAULT_AUTO_START);
        String logLevel = getString("sh3d.mcp.logLevel", fileProps, DEFAULT_LOG_LEVEL);

        boolean requireToken = getRequireToken(fileProps, unreadable, warnings::add);
        PluginConfig config = new PluginConfig(port, autoStart, logLevel, requireToken, warnings);
        warnings.forEach(warningHandler);
        return config;
    }

    public int getPort() {
        return port;
    }

    public boolean isAutoStart() {
        return autoStart;
    }

    public String getLogLevel() {
        return logLevel;
    }

    /** Неизменяемый снимок всех предупреждений этой загрузки конфигурации. */
    public List<String> getWarnings() {
        return warnings;
    }

    /** Требовать токен: по умолчанию выключено, при непрочитанном файле — включено. */
    public boolean isRequireToken() {
        return requireToken;
    }

    /** Writes {@code sh3d.mcp.requireToken} to sh3d-mcp.properties, keeping every other key — contract S, T8. */
    public static synchronized void saveRequireToken(boolean value) throws IOException {
        Path configPath = resolveConfigPath();
        if (configPath == null) {
            throw new IOException("Plugin configuration path is not configured");
        }
        Properties props = new Properties();
        if (Files.exists(configPath)) {
            // В отличие от load(), ошибка чтения не позволяет отбросить остальные настройки.
            try (InputStream in = Files.newInputStream(configPath)) {
                props.load(in);
            } catch (IllegalArgumentException e) {
                throw new IOException("Could not read configuration file '"
                        + LogEscaper.escapeControls(configPath.toString()) + "'", e);
            }
        }
        props.setProperty(REQUIRE_TOKEN_PROPERTY, Boolean.toString(value));
        Path dir = configPath.toAbsolutePath().getParent();
        Files.createDirectories(dir);
        Path tmp = Files.createTempFile(dir, ".sh3d-mcp-config-", ".tmp");
        try {
            try (OutputStream out = Files.newOutputStream(tmp)) {
                props.store(out, "Sweet Home 3D MCP plugin");
            }
            Files.move(tmp, configPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /**
     * Path of the bearer token file. Deliberately not overridable via system property,
     * so the token never appears on a command line.
     */
    public Path getTokenPath() {
        return resolveTokenPath();
    }

    static Path resolveConfigPath() {
        Path dir = resolvePluginDir();
        return dir == null ? null : dir.resolve("sh3d-mcp.properties");
    }

    public static Path resolveTokenPath() {
        Path dir = resolvePluginDir();
        return dir == null ? null : dir.resolve("sh3d-mcp.token");
    }

    public static Path resolveLogPath() {
        Path dir = resolvePluginDir();
        return dir == null ? null : dir.resolve("sh3d-mcp.log");
    }

    private static Path resolvePluginDir() {
        String appData = System.getenv("APPDATA");
        if (appData != null && !appData.isEmpty()) {
            return Paths.get(appData, "eTeks", "Sweet Home 3D", "plugins");
        }
        String home = System.getProperty("user.home");
        if (home == null || home.isEmpty()) {
            return null;
        }
        String osName = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (osName.startsWith("mac")) {
            return Paths.get(home, "Library", "Application Support",
                    "eTeks", "Sweet Home 3D", "plugins");
        }
        return Paths.get(home, ".eteks", "sweethome3d", "plugins");
    }

    private static int getInt(String key, Properties fileProps, int defaultValue) {
        String sysVal = System.getProperty(key);
        if (sysVal != null) {
            try {
                return Integer.parseInt(sysVal);
            } catch (NumberFormatException e) {
                // fallthrough
            }
        }
        String fileVal = fileProps.getProperty(key);
        if (fileVal != null) {
            try {
                return Integer.parseInt(fileVal);
            } catch (NumberFormatException e) {
                // fallthrough
            }
        }
        return defaultValue;
    }

    private static String getString(String key, Properties fileProps, String defaultValue) {
        String sysVal = System.getProperty(key);
        if (sysVal != null) {
            return sysVal;
        }
        String fileVal = fileProps.getProperty(key);
        if (fileVal != null) {
            return fileVal;
        }
        return defaultValue;
    }

    private static boolean getBoolean(String key, Properties fileProps, boolean defaultValue) {
        String sysVal = System.getProperty(key);
        if (sysVal != null) {
            return Boolean.parseBoolean(sysVal);
        }
        String fileVal = fileProps.getProperty(key);
        if (fileVal != null) {
            return Boolean.parseBoolean(fileVal);
        }
        return defaultValue;
    }

    private static boolean getRequireToken(Properties fileProps, boolean defaultValue,
                                           Consumer<String> warningHandler) {
        String value = getString(REQUIRE_TOKEN_PROPERTY, fileProps, null);
        if (value == null) {
            return defaultValue;
        }
        String trimmed = value.trim();
        if ("true".equalsIgnoreCase(trimmed)) {
            return true;
        }
        if ("false".equalsIgnoreCase(trimmed)) {
            return false;
        }
        warningHandler.accept("Invalid value for " + REQUIRE_TOKEN_PROPERTY + ": '" + LogEscaper.escape(value)
                + "'; token authentication is required");
        return true;
    }
}
