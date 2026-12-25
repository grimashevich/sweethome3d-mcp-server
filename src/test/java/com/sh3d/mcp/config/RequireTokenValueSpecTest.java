package com.sh3d.mcp.config;

import com.sh3d.mcp.SpecLogCapture;
import com.sh3d.mcp.SpecLogLines;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Значение {@code sh3d.mcp.requireToken}: после среза пробелов по краям
 * {@code true}/{@code false} без учёта регистра — как написано; любое иное значение ({@code yes}, {@code 1},
 * {@code on}, пустая строка…) — токен требуется (безопасный отказ) и в журнал плагина уходит предупреждение;
 * нет ключа — выключено, как прежде.
 * Оба источника: системное свойство и файл {@code sh3d-mcp.properties}.
 */
class RequireTokenValueSpecTest {

    private static final String KEY = PluginConfig.REQUIRE_TOKEN_PROPERTY;

    enum Source { SYSTEM_PROPERTY, FILE }

    @TempDir
    Path home;

    private String savedHome;
    private String savedKey;

    @BeforeEach
    void redirectHome() {
        assumeTrue(System.getenv("APPDATA") == null || System.getenv("APPDATA").isEmpty(),
                "APPDATA is set; cannot redirect the plugins folder by user.home");
        savedHome = System.getProperty("user.home");
        savedKey = System.getProperty(KEY);
        System.setProperty("user.home", home.toString());
        System.clearProperty(KEY);
        Path config = PluginConfig.resolveConfigPath();
        assumeTrue(config != null && config.startsWith(home), "config path not redirected into the temp home");
    }

    @AfterEach
    void restore() {
        if (savedHome != null) {
            System.setProperty("user.home", savedHome);
        }
        if (savedKey == null) {
            System.clearProperty(KEY);
        } else {
            System.setProperty(KEY, savedKey);
        }
    }

    private static void writeFileValue(String value) throws IOException {
        Properties props = new Properties();
        props.setProperty("sh3d.mcp.port", "9988");
        if (value != null) {
            props.setProperty(KEY, value);
        }
        Path path = PluginConfig.resolveConfigPath();
        Files.createDirectories(path.getParent());
        try (OutputStream out = Files.newOutputStream(path)) {
            props.store(out, "spec");
        }
    }

    private static void set(Source source, String value) throws IOException {
        if (source == Source.SYSTEM_PROPERTY) {
            System.setProperty(KEY, value);
        } else {
            writeFileValue(value);
        }
    }

    /** Предупреждения журнала плагина, где назван ключ настройки. */
    private static List<String> keyWarnings(SpecLogCapture log) {
        List<String> found = new ArrayList<>();
        for (String warning : log.warnings()) {
            if (warning.contains(KEY)) {
                found.add(warning);
            }
        }
        return found;
    }

    private static Stream<Arguments> both(String... values) {
        List<Arguments> args = new ArrayList<>();
        for (Source source : Source.values()) {
            for (String value : values) {
                args.add(Arguments.of(source, value));
            }
        }
        return args.stream();
    }

    static Stream<Arguments> exactValues() {
        return both("true", "TRUE", "True", "tRuE", "false", "FALSE", "False", "fAlSe");
    }

    static Stream<Arguments> otherValues() {
        return both("yes", "1", "on", "", "no", "0", "off", "enabled", "null", "t", "\"false\"");
    }

    // Страховка: true/false без учёта регистра читаются как написано, без предупреждения.
    @ParameterizedTest(name = "{0} = [{1}]")
    @MethodSource("exactValues")
    void exactTrueOrFalseIgnoringCaseIsTakenAsWritten(Source source, String value) throws IOException {
        set(source, value);
        try (SpecLogCapture log = new SpecLogCapture()) {
            PluginConfig config = PluginConfig.load();

            assertEquals(value.equalsIgnoreCase("true"), config.isRequireToken(), source + " = " + value);
            assertEquals(new ArrayList<String>(), keyWarnings(log), "a valid value must not be warned about");
            assertEquals(source == Source.FILE ? 9988 : PluginConfig.DEFAULT_PORT, config.getPort(),
                    "the other settings still load");
        }
    }

    // Любое иное значение — токен требуется, в журнале плагина предупреждение с именем ключа.
    @ParameterizedTest(name = "{0} = [{1}]")
    @MethodSource("otherValues")
    void anyOtherValueRequiresTheTokenAndWarns(Source source, String value) throws IOException {
        set(source, value);
        try (SpecLogCapture log = new SpecLogCapture()) {
            PluginConfig config = PluginConfig.load();

            assertTrue(config.isRequireToken(), "an unrecognised value must fail safe (token required): ["
                    + value + "] from " + source);
            assertFalse(keyWarnings(log).isEmpty(), "a warning naming " + KEY + " must reach the plugin log: "
                    + log.warnings());
        }
    }

    // Пробелы по краям срезаются, затем true/false сравниваются без учёта регистра:
    // такое значение — верное, без предупреждения. Ведущие пробелы в файле срезает и сам формат properties.
    @ParameterizedTest(name = "{0} = [{1}]")
    @MethodSource("paddedValues")
    void surroundingWhitespaceIsTrimmedBeforeComparing(Source source, String value) throws IOException {
        set(source, value);
        try (SpecLogCapture log = new SpecLogCapture()) {
            PluginConfig config = PluginConfig.load();

            assertEquals(value.trim().equalsIgnoreCase("true"), config.isRequireToken(),
                    "[" + value + "] from " + source);
            assertEquals(new ArrayList<String>(), keyWarnings(log), "a padded valid value must not be warned about");
        }
    }

    static Stream<Arguments> paddedValues() {
        return Stream.of(
                Arguments.of(Source.SYSTEM_PROPERTY, " false"),
                Arguments.of(Source.SYSTEM_PROPERTY, "false "),
                Arguments.of(Source.SYSTEM_PROPERTY, " TRUE"),
                Arguments.of(Source.SYSTEM_PROPERTY, "true "),
                Arguments.of(Source.SYSTEM_PROPERTY, "\ttrue\t"),
                Arguments.of(Source.FILE, "false "),
                Arguments.of(Source.FILE, "false\t"),
                Arguments.of(Source.FILE, "True  "));
    }

    // Пустое после среза — как пустая строка: токен требуется, предупреждение.
    @ParameterizedTest(name = "{0} = [{1}]")
    @MethodSource("blankValues")
    void blankAfterTrimmingRequiresTheTokenAndWarns(Source source, String value) throws IOException {
        set(source, value);
        try (SpecLogCapture log = new SpecLogCapture()) {
            assertTrue(PluginConfig.load().isRequireToken(), "[" + value + "] from " + source);
            assertFalse(keyWarnings(log).isEmpty(), log.warnings().toString());
        }
    }

    static Stream<Arguments> blankValues() {
        return both("   ", "\t", " \t ");
    }

    // Приоритет источников прежний: неверное системное свойство побеждает верный файл — токен требуется.
    @Test
    void invalidSystemPropertyWinsOverAValidFile() throws IOException {
        writeFileValue("false");
        System.setProperty(KEY, "yes");
        try (SpecLogCapture log = new SpecLogCapture()) {
            assertTrue(PluginConfig.load().isRequireToken());
            assertFalse(keyWarnings(log).isEmpty(), log.warnings().toString());
        }
    }

    // Страховка: верное системное свойство по-прежнему побеждает файл, даже неверный.
    @Test
    void validSystemPropertyStillWinsOverAnInvalidFile() throws IOException {
        writeFileValue("yes");
        System.setProperty(KEY, "false");
        assertFalse(PluginConfig.load().isRequireToken());
    }

    // Страховка: нет ключа ни в одном источнике — выключено и без предупреждения.
    @Test
    void missingKeyDefaultsToOffWithoutWarning() throws IOException {
        writeFileValue(null);
        try (SpecLogCapture log = new SpecLogCapture()) {
            assertFalse(PluginConfig.load().isRequireToken());
            assertEquals(new ArrayList<String>(), keyWarnings(log));
        }
    }

    // Предупреждение называет не только ключ, но и само нераспознанное значение.
    @ParameterizedTest(name = "{0} = [{1}]")
    @MethodSource("namedValues")
    void warningNamesTheValue(Source source, String value) throws IOException {
        set(source, value);
        try (SpecLogCapture log = new SpecLogCapture()) {
            assertTrue(PluginConfig.load().isRequireToken());

            List<String> warnings = keyWarnings(log);
            assertFalse(warnings.isEmpty(), log.warnings().toString());
            assertTrue(warnings.stream().anyMatch(w -> w.contains(value)),
                    "the warning must name the value [" + value + "]: " + warnings);
        }
    }

    static Stream<Arguments> namedValues() {
        return both("sometimes", "yes-please", "enabled");
    }

    // Значение из конфигурации попадает в предупреждение одной строкой: перевод строки, ESC, NEL и разделители
    // строк в нём экранированы обратимо — следующую запись журнала им не подделать. Управляющие символы стоят
    // в середине, чтобы срез пробелов по краям их не убрал.
    @ParameterizedTest(name = "{0} = [{1}]")
    @MethodSource("forgedValues")
    void warningKeepsTheValueOnOneLine(Source source, String value) throws IOException {
        set(source, value);
        try (SpecLogCapture log = new SpecLogCapture()) {
            assertTrue(PluginConfig.load().isRequireToken(), "an unrecognised value still requires the token");

            List<String> warnings = keyWarnings(log);
            assertFalse(warnings.isEmpty(), "a warning naming " + KEY + " must reach the plugin log: "
                    + SpecLogLines.visible(log.warnings()));
            SpecLogLines.assertLoggedOnOneLine(warnings, value);
        }
    }

    static Stream<Arguments> forgedValues() {
        List<String> values = new ArrayList<>();
        for (char c : SpecLogLines.INJECTED) {
            values.add("maybe" + c + "SEVERE: " + SpecLogLines.MARKER);
        }
        values.add("maybe\r\nSEVERE: " + SpecLogLines.MARKER);
        return both(values.toArray(new String[0]));
    }
}
