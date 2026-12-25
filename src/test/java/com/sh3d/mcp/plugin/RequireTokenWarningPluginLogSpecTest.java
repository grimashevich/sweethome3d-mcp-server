package com.sh3d.mcp.plugin;

import com.sh3d.mcp.config.PluginConfig;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Предупреждение о нераспознанном значении {@code sh3d.mcp.requireToken} попадает в журнал плагина — файл
 * {@code sh3d-mcp.log} в каталоге плагинов — уже при первом запуске плагина.
 * Плагин запускается как в Sweet Home 3D, через {@code getActions()}, с каталогом плагинов во временном
 * домашнем каталоге и без автозапуска сервера.
 */
class RequireTokenWarningPluginLogSpecTest {

    private static final String KEY = PluginConfig.REQUIRE_TOKEN_PROPERTY;

    @TempDir
    Path home;

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static String readPluginLog(Path pluginsDir) throws IOException {
        StringBuilder text = new StringBuilder();
        try (Stream<Path> files = Files.list(pluginsDir)) {
            for (Path p : (Iterable<Path>) files::iterator) {
                String name = p.getFileName().toString();
                if (name.startsWith("sh3d-mcp.log") && !name.endsWith(".lck")) {
                    text.append(new String(Files.readAllBytes(p), StandardCharsets.UTF_8));
                }
            }
        }
        return text.toString();
    }

    @Test
    void unrecognisedValueIsWarnedInThePluginLogFileOnFirstStart() throws Exception {
        assumeTrue(System.getenv("APPDATA") == null || System.getenv("APPDATA").isEmpty(),
                "APPDATA is set; cannot redirect the plugins folder by user.home");
        Map<String, String> saved = new LinkedHashMap<>();
        for (String key : new String[] {"user.home", KEY, "sh3d.mcp.autoStart", "sh3d.mcp.port"}) {
            saved.put(key, System.getProperty(key));
        }
        Logger pluginLogger = Logger.getLogger("com.sh3d.mcp");
        Level savedLevel = pluginLogger.getLevel();
        try {
            System.setProperty("user.home", home.toString());
            Path log = PluginConfig.resolveLogPath();
            assumeTrue(log != null && log.startsWith(home), "log path not redirected into the temp home");
            // каталог плагинов существует: в нём установлен сам плагин
            Files.createDirectories(log.getParent());
            System.setProperty(KEY, "yes");
            System.setProperty("sh3d.mcp.autoStart", "false");
            System.setProperty("sh3d.mcp.port", String.valueOf(freePort()));

            SH3DMcpPlugin plugin = new SH3DMcpPlugin();
            try {
                plugin.getActions();
            } finally {
                plugin.destroy();
            }

            String text = readPluginLog(log.getParent());
            assertFalse(text.isEmpty(), "precondition: the plugin wrote its log file");
            assertTrue(text.contains(KEY), "the warning about " + KEY + " must reach sh3d-mcp.log:\n" + text);
        } finally {
            pluginLogger.setLevel(savedLevel);
            for (Map.Entry<String, String> e : saved.entrySet()) {
                if (e.getValue() == null) {
                    System.clearProperty(e.getKey());
                } else {
                    System.setProperty(e.getKey(), e.getValue());
                }
            }
        }
    }

    /**
     * Запускает плагин, как Sweet Home 3D, с домашним каталогом {@code userHome} и данным значением ключа и
     * возвращает текст его файла журнала.
     */
    private static String pluginLogWith(Path userHome, String value) throws Exception {
        assumeTrue(System.getenv("APPDATA") == null || System.getenv("APPDATA").isEmpty(),
                "APPDATA is set; cannot redirect the plugins folder by user.home");
        Map<String, String> saved = new LinkedHashMap<>();
        for (String key : new String[] {"user.home", KEY, "sh3d.mcp.autoStart", "sh3d.mcp.port"}) {
            saved.put(key, System.getProperty(key));
        }
        Logger pluginLogger = Logger.getLogger("com.sh3d.mcp");
        Level savedLevel = pluginLogger.getLevel();
        try {
            System.setProperty("user.home", userHome.toString());
            Path log = PluginConfig.resolveLogPath();
            assumeTrue(log != null && log.startsWith(userHome), "log path not redirected into the temp home");
            Files.createDirectories(log.getParent());
            System.setProperty(KEY, value);
            System.setProperty("sh3d.mcp.autoStart", "false");
            System.setProperty("sh3d.mcp.port", String.valueOf(freePort()));

            SH3DMcpPlugin plugin = new SH3DMcpPlugin();
            try {
                plugin.getActions();
            } finally {
                plugin.destroy();
            }
            return readPluginLog(log.getParent());
        } finally {
            pluginLogger.setLevel(savedLevel);
            for (Map.Entry<String, String> e : saved.entrySet()) {
                if (e.getValue() == null) {
                    System.clearProperty(e.getKey());
                } else {
                    System.setProperty(e.getKey(), e.getValue());
                }
            }
        }
    }

    // Значение с переводом строки не подделывает запись в файле журнала: маркер из значения стоит в той же
    // строке файла, что и имя ключа, а не начинает свою строку «SEVERE: …».
    @Test
    void valueWithLineBreakStaysOnTheWarningLineOfThePluginLogFile() throws Exception {
        String marker = "FORGED-ENTRY";
        String[] values = {"maybe\nSEVERE: " + marker, "maybe\r\nSEVERE: " + marker, "maybe\rSEVERE: " + marker};
        for (int i = 0; i < values.length; i++) {
            String text = pluginLogWith(home.resolve("run" + i), values[i]);

            assertTrue(text.contains(KEY), "the warning about " + KEY + " must reach sh3d-mcp.log:\n" + text);
            boolean markerSeen = false;
            for (String line : text.split("\r?\n|\r", -1)) {
                if (line.contains(marker)) {
                    markerSeen = true;
                    assertTrue(line.contains(KEY), "the value broke out of the warning line in sh3d-mcp.log: ["
                            + line + "]\n" + text);
                }
            }
            assertTrue(markerSeen, "the value must be named in the warning:\n" + text);
        }
    }
}
