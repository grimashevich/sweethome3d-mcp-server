package com.sh3d.mcp.config;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Открытый список предупреждений совпадает с обработчиком и не допускает изменения. */
class ConfigWarningsSpecTest {
    @TempDir Path home;
    private final Map<String, String> saved = new LinkedHashMap<>();
    private Path file;

    @BeforeEach
    void isolate() {
        for (String key : new String[] {"user.home", PluginConfig.REQUIRE_TOKEN_PROPERTY,
                "sh3d.mcp.port", "sh3d.mcp.autoStart", "sh3d.mcp.logLevel"}) saved.put(key, System.getProperty(key));
        assumeTrue(System.getenv("APPDATA") == null || System.getenv("APPDATA").isEmpty(), "Требуется пустой APPDATA");
        System.setProperty("user.home", home.toString());
        saved.keySet().stream().filter(k -> !k.equals("user.home")).forEach(System::clearProperty);
        file = PluginConfig.resolveConfigPath();
        assumeTrue(file != null && file.startsWith(home), "Требуется временная папка плагинов");
    }

    @AfterEach
    void restore() {
        saved.forEach((k, v) -> { if (v == null) System.clearProperty(k); else System.setProperty(k, v); });
    }

    @SuppressWarnings("unchecked")
    private static List<String> warnings(PluginConfig config) throws Exception {
        Method method;
        try {
            method = PluginConfig.class.getMethod("getWarnings");
        } catch (NoSuchMethodException e) {
            return fail("Нет открытого метода PluginConfig.getWarnings()", e);
        }
        assertEquals(List.class, method.getReturnType(), "getWarnings должен возвращать List<String>");
        Object value = method.invoke(config);
        assertInstanceOf(List.class, value, "getWarnings не должен возвращать null");
        for (Object item : (List<?>) value) assertInstanceOf(String.class, item);
        return (List<String>) value;
    }

    private static void assertImmutable(List<String> warnings) {
        assertThrows(UnsupportedOperationException.class, () -> warnings.add("подмена"));
        if (!warnings.isEmpty()) {
            assertThrows(UnsupportedOperationException.class, () -> warnings.set(0, "подмена"));
            assertThrows(UnsupportedOperationException.class, () -> warnings.remove(0));
            assertThrows(UnsupportedOperationException.class, warnings::clear);
        }
    }

    @Test
    void missingFileHasEmptyImmutableWarnings() throws Exception {
        List<String> delivered = new ArrayList<>();
        List<String> result = warnings(PluginConfig.load(delivered::add));
        assertEquals(List.of(), delivered);
        assertEquals(delivered, result);
        assertImmutable(result);
    }

    @ParameterizedTest
    @ValueSource(strings = {"true", "false"})
    void validFileHasEmptyImmutableWarnings(String value) throws Exception {
        Files.createDirectories(file.getParent());
        Files.write(file, (PluginConfig.REQUIRE_TOKEN_PROPERTY + "=" + value + "\n")
                .getBytes(StandardCharsets.ISO_8859_1));
        List<String> delivered = new ArrayList<>();
        List<String> result = warnings(PluginConfig.load(delivered::add));
        assertEquals(List.of(), delivered);
        assertEquals(delivered, result);
        assertImmutable(result);
    }

    @ParameterizedTest(name = "Неверный флаг из системного свойства: {0}")
    @ValueSource(booleans = {false, true})
    void invalidFlagIsKeptVerbatimAndCannotBeChanged(boolean systemProperty) throws Exception {
        String value = "sometimes-marker";
        if (systemProperty) System.setProperty(PluginConfig.REQUIRE_TOKEN_PROPERTY, value);
        else {
            Files.createDirectories(file.getParent());
            Files.write(file, (PluginConfig.REQUIRE_TOKEN_PROPERTY + "=" + value + "\n")
                    .getBytes(StandardCharsets.ISO_8859_1));
        }
        List<String> delivered = new ArrayList<>();
        PluginConfig config = PluginConfig.load(delivered::add);
        List<String> result = warnings(config);
        assertEquals(1, delivered.size());
        assertEquals(delivered, result, "Список и обработчик должны получать одинаковые тексты в том же порядке");
        assertTrue(result.get(0).contains(value));
        assertImmutable(result);
        List<String> snapshot = new ArrayList<>(result);
        delivered.clear();
        System.clearProperty(PluginConfig.REQUIRE_TOKEN_PROPERTY);
        Files.deleteIfExists(file);
        PluginConfig.load(w -> { });
        assertEquals(snapshot, warnings(config), "Последующая загрузка не меняет предупреждения прежней конфигурации");
    }

    @Test
    void unreadableFileWarningIsAlsoKeptInTheImmutableList() throws Exception {
        Files.createDirectories(file);
        List<String> delivered = new ArrayList<>();
        PluginConfig config = PluginConfig.load(delivered::add);
        List<String> result = warnings(config);
        assertEquals(1, delivered.size());
        assertEquals(delivered, result);
        assertTrue(result.get(0).contains(file.toString()));
        assertImmutable(result);
    }

    @Test
    void allWarningsFromUnreadableFileAndInvalidSystemFlagArePreservedInOrder() throws Exception {
        Files.createDirectories(file);
        System.setProperty(PluginConfig.REQUIRE_TOKEN_PROPERTY, "combined-warning-marker");
        List<String> delivered = new ArrayList<>();
        PluginConfig config = PluginConfig.load(delivered::add);
        List<String> result = warnings(config);
        assertTrue(config.isRequireToken());
        assertEquals(2, delivered.size(), "Нужны предупреждения о непрочитанном файле и неверном системном флаге");
        assertEquals(delivered, result, "Список должен сохранять все тексты и порядок обработчика");
        assertTrue(result.stream().anyMatch(w -> w.contains(file.toString())));
        assertTrue(result.stream().anyMatch(w -> w.contains("combined-warning-marker")));
        assertImmutable(result);
    }
}
