package com.sh3d.mcp.plugin;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.InputStream;
import java.text.MessageFormat;
import java.util.List;
import java.util.Properties;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/** Предупреждения переведены в каждом файле локали, без неявного наследования из базового ресурса. */
class ConfigWarningI18nSpecTest {
    static Stream<String> resources() {
        return Stream.of("", "_bg", "_cs", "_de", "_el", "_es", "_fr", "_hu", "_it", "_ja",
                "_nl", "_pl", "_pt", "_pt_BR", "_ru", "_sv", "_vi", "_zh_CN", "_zh_TW")
                .map(suffix -> "/com/sh3d/mcp/plugin/McpPlugin" + suffix + ".properties");
    }

    private static Properties load(String resource) throws Exception {
        Properties result = new Properties();
        try (InputStream input = ConfigWarningI18nSpecTest.class.getResourceAsStream(resource)) {
            assertNotNull(input, "Нет файла локали " + resource);
            result.load(input);
        }
        return result;
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("resources")
    void allThreeWarningStringsArePresentAndNonEmpty(String resource) throws Exception {
        Properties properties = load(resource);
        assertAll(List.of("dialog.token.configWarning", "dialog.token.configWarning.title",
                "dialog.token.configWarning.message").stream().map(key -> (org.junit.jupiter.api.function.Executable) () -> {
                    String value = properties.getProperty(key);
                    assertNotNull(value, resource + ": нет ключа " + key);
                    assertFalse(value.trim().isEmpty(), resource + ": пустой ключ " + key);
                }));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("resources")
    void startupMessageActuallySubstitutesWarningsIntoPlaceholder(String resource) throws Exception {
        String pattern = load(resource).getProperty("dialog.token.configWarning.message");
        assertNotNull(pattern, resource + ": нет ключа dialog.token.configWarning.message");
        assertTrue(pattern.contains("{0}"), resource + ": нужен заполнитель {0}");
        String marker = "first-warning-marker\nsecond-warning-marker";
        String message = assertDoesNotThrow(() -> new MessageFormat(pattern).format(new Object[] {marker}));
        assertTrue(message.contains(marker), resource + ": предупреждения должны подставляться в сообщение");
    }
}
