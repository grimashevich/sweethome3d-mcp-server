package com.sh3d.mcp.config;

import com.sh3d.mcp.SpecLogCapture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.MockedStatic;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

/** Путь в предупреждении можно копировать, а управляющие символы не создают строки журнала. */
class ConfigWarningPathSpecTest {
    @TempDir Path home;
    private final Map<String, String> saved = new LinkedHashMap<>();

    @BeforeEach
    void isolate() throws IOException {
        for (String key : new String[] {"user.home", PluginConfig.REQUIRE_TOKEN_PROPERTY,
                "sh3d.mcp.port", "sh3d.mcp.autoStart", "sh3d.mcp.logLevel"}) {
            saved.put(key, System.getProperty(key));
        }
        assumeTrue(System.getenv("APPDATA") == null || System.getenv("APPDATA").isEmpty(), "Требуется пустой APPDATA");
        assumeTrue(Files.getFileStore(home).supportsFileAttributeView("posix"), "Требуется POSIX");
        System.setProperty("user.home", home.toString());
        saved.keySet().stream().filter(key -> !key.equals("user.home")).forEach(System::clearProperty);
    }

    @AfterEach
    void restore() {
        saved.forEach((key, value) -> {
            if (value == null) System.clearProperty(key);
            else System.setProperty(key, value);
        });
    }

    private Path unreadableFileInHome(String name) throws IOException {
        Path redirectedHome = home.resolve(name);
        System.setProperty("user.home", redirectedHome.toString());
        Path file = PluginConfig.resolveConfigPath();
        assertNotNull(file);
        assertTrue(file.startsWith(redirectedHome), "Настройки должны находиться во временной папке");
        Files.createDirectories(file);
        return file;
    }

    private static void assertSingleLine(String warning) {
        assertFalse(warning.codePoints().anyMatch(codePoint -> Character.isISOControl(codePoint)
                        || codePoint == 0x2028 || codePoint == 0x2029),
                "Управляющие символы и разделители строк должны быть экранированы: " + warning);
    }

    private static void assertPathInBothWarningChannels(String expectedPath) {
        List<String> delivered = new ArrayList<>();
        PluginConfig config = assertDoesNotThrow(() -> PluginConfig.load(delivered::add));
        assertAll(
                () -> assertTrue(config.isRequireToken()),
                () -> assertEquals(delivered, config.getWarnings()),
                () -> {
                    assertEquals(1, delivered.size(), "Нужно одно предупреждение о файле");
                    assertTrue(delivered.get(0).contains(expectedPath), delivered.toString());
                    assertSingleLine(delivered.get(0));
                },
                () -> {
                    try (SpecLogCapture capture = new SpecLogCapture()) {
                        assertDoesNotThrow(() -> { PluginConfig.load(); });
                        List<String> logged = capture.warnings();
                        assertEquals(1, logged.size(), "В журнале нужно одно предупреждение о файле");
                        assertTrue(logged.get(0).contains(expectedPath), logged.toString());
                        assertSingleLine(logged.get(0));
                    }
                });
    }

    @Test
    void windowsBackslashesInRealPluginDirectoryPathAreNotDoubled() throws IOException {
        Path file = unreadableFileInHome("C:\\users\\alice");
        assertTrue(file.toString().contains("C:\\users\\alice"));
        assertPathInBothWarningChannels(file.toString());
    }

    static Stream<Arguments> controls() {
        return Stream.of(
                Arguments.of("CR", "\r", "\\u000D"),
                Arguments.of("LF", "\n", "\\u000A"),
                Arguments.of("CRLF", "\r\n", "\\u000D\\u000A"),
                Arguments.of("TAB", "\t", "\\u0009"),
                Arguments.of("ESC", "\u001B", "\\u001B"),
                Arguments.of("DEL", "\u007F", "\\u007F"),
                Arguments.of("NEL", "\u0085", "\\u0085"),
                Arguments.of("LS", "\u2028", "\\u2028"),
                Arguments.of("PS", "\u2029", "\\u2029"));
    }

    @ParameterizedTest(name = "Символ в пути: {0}")
    @MethodSource("controls")
    void controlsInRealPluginDirectoryPathRemainEscaped(String name, String control, String escaped)
            throws IOException {
        Path file = unreadableFileInHome("before-" + control + "-after");
        assertPathInBothWarningChannels(file.toString().replace(control, escaped));
    }

    @Test
    void nulInDiagnosticPathIsEscaped() {
        // NUL недопустим в настоящем имени файла; подставляем путь на границе файловой системы.
        String diagnosticPath = home + "/before-\0-after/sh3d-mcp.properties";
        Path file = mock(Path.class);
        when(file.toString()).thenReturn(diagnosticPath);
        try (MockedStatic<PluginConfig> paths = mockStatic(PluginConfig.class, CALLS_REAL_METHODS);
             MockedStatic<Files> files = mockStatic(Files.class, CALLS_REAL_METHODS)) {
            paths.when(PluginConfig::resolveConfigPath).thenReturn(file);
            files.when(() -> Files.notExists(eq(file), any(LinkOption[].class))).thenReturn(false);
            files.when(() -> Files.exists(eq(file), any(LinkOption[].class))).thenReturn(true);
            files.when(() -> Files.newInputStream(eq(file), any(OpenOption[].class)))
                    .thenThrow(new IOException("Не удалось прочитать файл"));
            assertPathInBothWarningChannels(diagnosticPath.replace("\0", "\\u0000"));
        }
    }
}
