package com.sh3d.mcp.config;

import com.sh3d.mcp.SpecLogCapture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.Arguments;
import org.mockito.MockedStatic;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;

/** Непрочитанный файл включает токен и целиком отбрасывается; отсутствие файла безопасно для прежнего режима. */
class UnreadableConfigSpecTest {
    enum Failure {
        DIRECTORY, NO_READ_PERMISSION, MID_READ_ERROR,
        MALFORMED_UNICODE, UNESCAPED_WINDOWS_PATH, DANGLING_SYMLINK
    }

    @TempDir Path home;
    private final Map<String, String> saved = new LinkedHashMap<>();
    private Path file;

    @BeforeEach
    void isolateConfiguration() {
        for (String key : new String[] {"user.home", PluginConfig.REQUIRE_TOKEN_PROPERTY,
                "sh3d.mcp.port", "sh3d.mcp.autoStart", "sh3d.mcp.logLevel"}) {
            saved.put(key, System.getProperty(key));
        }
        assumeTrue(System.getenv("APPDATA") == null || System.getenv("APPDATA").isEmpty(),
                "Папку плагинов нельзя перенаправить при заданном APPDATA");
        System.setProperty("user.home", home.toString());
        saved.keySet().stream().filter(k -> !k.equals("user.home")).forEach(System::clearProperty);
        file = PluginConfig.resolveConfigPath();
        assumeTrue(file != null && file.startsWith(home), "Настройки должны находиться во временной папке");
    }

    @AfterEach
    void restoreProperties() {
        saved.forEach((key, value) -> {
            if (value == null) System.clearProperty(key);
            else System.setProperty(key, value);
        });
    }

    private void unreadable(Failure failure, Consumer<Path> check) throws IOException {
        Files.createDirectories(file.getParent());
        if (failure == Failure.DIRECTORY) {
            Files.createDirectory(file);
            check.accept(file);
        } else if (failure == Failure.NO_READ_PERMISSION) {
            assumeTrue(Files.getFileStore(home).supportsFileAttributeView("posix"), "Требуется POSIX");
            assumeTrue(!"root".equals(System.getProperty("user.name")), "Под root проверка запрета чтения пропускается");
            Files.write(file, "sh3d.mcp.requireToken=false\n".getBytes(StandardCharsets.ISO_8859_1));
            Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(file);
            try {
                Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("---------"));
                // Эффективный root и другие пользователи с обходом прав не проверяют запрет чтения.
                assumeTrue(!Files.isReadable(file), "Чтение должно быть запрещено; root пропускает этот случай");
                check.accept(file);
            } finally {
                Files.setPosixFilePermissions(file, permissions);
            }
        } else if (failure == Failure.MALFORMED_UNICODE || failure == Failure.UNESCAPED_WINDOWS_PATH) {
            // Пишем исходные байты: Properties.store экранировал бы ошибочную последовательность.
            Files.write(file, malformedProperties(failure));
            check.accept(file);
        } else if (failure == Failure.DANGLING_SYMLINK) {
            assumeTrue(Files.getFileStore(home).supportsFileAttributeView("posix"), "Требуется POSIX");
            Path missingTarget = file.resolveSibling("missing-config-target.properties");
            Files.createSymbolicLink(file, missingTarget.getFileName());
            assertTrue(Files.isSymbolicLink(file), "На месте настроек должна существовать сама ссылка");
            assertTrue(Files.exists(file, LinkOption.NOFOLLOW_LINKS));
            assertFalse(Files.exists(missingTarget), "Цель ссылки должна отсутствовать");
            check.accept(file);
        } else {
            String prefix = "sh3d.mcp.port=12345\nsh3d.mcp.autoStart=false\n"
                    + "sh3d.mcp.logLevel=FINE\nsh3d.mcp.requireToken=false\n";
            byte[] bytes = (prefix + "unread.tail=value\n").getBytes(StandardCharsets.ISO_8859_1);
            Files.write(file, bytes);
            FailingRead input = new FailingRead(bytes, prefix.length());
            // Конечный поток отдаёт несколько целых настроек, затем выдаёт IOException до конца файла.
            try (MockedStatic<Files> files = mockStatic(Files.class, CALLS_REAL_METHODS)) {
                files.when(() -> Files.newInputStream(eq(file), any(OpenOption[].class))).thenReturn(input);
                try {
                    check.accept(file);
                } finally {
                    assertTrue(input.failed, "Сценарий должен дойти до ошибки чтения после префикса");
                    assertTrue(input.closed, "Поток после ошибки должен быть закрыт");
                }
            }
        }
    }

    private static byte[] malformedProperties(Failure failure) {
        String prefix = "sh3d.mcp.port=12345\nsh3d.mcp.autoStart=false\n"
                + "sh3d.mcp.logLevel=FINE\nsh3d.mcp.requireToken=false\n";
        String broken = failure == Failure.UNESCAPED_WINDOWS_PATH
                ? "sh3d.mcp.port=C:\\users\\alice\n" : "custom.invalid=\\u123z\n";
        return (prefix + broken).getBytes(StandardCharsets.ISO_8859_1);
    }

    private static final class FailingRead extends InputStream {
        private final byte[] bytes;
        private final int failureAt;
        private int position;
        boolean failed;
        boolean closed;

        FailingRead(byte[] bytes, int failureAt) {
            this.bytes = bytes;
            this.failureAt = failureAt;
        }

        @Override public int read() throws IOException {
            if (position >= failureAt) {
                failed = true;
                throw new IOException("Simulated read failure after complete properties");
            }
            return bytes[position++] & 0xff;
        }

        @Override public int read(byte[] buffer, int offset, int length) throws IOException {
            if (length == 0) return 0;
            if (position >= failureAt) return read();
            int count = Math.min(length, failureAt - position);
            System.arraycopy(bytes, position, buffer, offset, count);
            position += count;
            return count;
        }

        @Override public void close() { closed = true; }
    }

    private static void assertUnreadableWarning(List<String> warnings, Path path) {
        assertEquals(1, warnings.size(), "Нужно одно предупреждение о непрочитанном файле: " + warnings);
        String message = warnings.get(0);
        String english = message.toLowerCase(Locale.ROOT);
        assertAll(
                () -> assertTrue(message.contains(path.toString()), "Предупреждение должно содержать путь: " + message),
                () -> assertTrue(english.matches("(?s).*(read|load|unreadable|inaccessible).*"), message),
                () -> assertTrue(english.matches("(?s).*(cannot|can't|could not|unable|fail|error|unreadable|not read|not be read|inaccessible).*"), message),
                () -> assertTrue(english.contains("token"), message),
                () -> assertTrue(english.matches("(?s).*(requir|enabl|mandatory).*"), message));
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Failure.class)
    void unreadableFileRequiresTokenDiscardsAllKeysAndWarnsOnce(Failure failure) throws IOException {
        unreadable(failure, path -> {
            List<String> warnings = new ArrayList<>();
            PluginConfig config = assertDoesNotThrow(() -> PluginConfig.load(warnings::add));
            assertAll(
                    () -> assertTrue(config.isRequireToken(), "Непрочитанный файл должен включать токен"),
                    () -> assertEquals(PluginConfig.DEFAULT_PORT, config.getPort(), "Частично прочитанный порт отброшен"),
                    () -> assertEquals(PluginConfig.DEFAULT_AUTO_START, config.isAutoStart()),
                    () -> assertEquals(PluginConfig.DEFAULT_LOG_LEVEL, config.getLogLevel()),
                    () -> assertEquals(warnings, config.getWarnings(), "Предупреждение доступно и окнам плагина"),
                    () -> assertUnreadableWarning(warnings, path));
        });
    }

    @ParameterizedTest(name = "Журнал: {0}")
    @EnumSource(value = Failure.class, names = {"MALFORMED_UNICODE", "UNESCAPED_WINDOWS_PATH", "DANGLING_SYMLINK"})
    void unreadableFileAlsoWarnsOnceThroughDefaultLogger(Failure failure) throws IOException {
        unreadable(failure, path -> {
            try (SpecLogCapture capture = new SpecLogCapture()) {
                PluginConfig config = assertDoesNotThrow(() -> PluginConfig.load());
                assertAll(
                        () -> assertTrue(config.isRequireToken()),
                        () -> assertUnreadableWarning(capture.warnings(), path),
                        () -> assertEquals(1, config.getWarnings().size()));
            }
        });
    }

    @ParameterizedTest(name = "Сохранение: {0}")
    @EnumSource(value = Failure.class, names = {"MALFORMED_UNICODE", "UNESCAPED_WINDOWS_PATH"})
    void savingMalformedFileThrowsIOExceptionAndPreservesOriginalBytes(Failure failure) throws IOException {
        byte[] original = malformedProperties(failure);
        unreadable(failure, path -> assertAll(
                () -> assertThrows(IOException.class, () -> PluginConfig.saveRequireToken(true),
                        "Ошибка разбора должна сообщаться как ошибка чтения файла"),
                () -> assertArrayEquals(original, Files.readAllBytes(path),
                        "Битый файл нельзя перезаписывать при неудачном сохранении")));
    }

    static Stream<Arguments> explicitOverrides() {
        return Stream.of(Failure.values()).flatMap(failure -> Stream.of(
                Arguments.of(failure, " TrUe ", true), Arguments.of(failure, " FaLsE ", false)));
    }

    @ParameterizedTest(name = "{0}, системное свойство [{1}]")
    @MethodSource("explicitOverrides")
    void explicitSystemPropertyStillWinsOverUnreadableFile(Failure failure, String value, boolean expected)
            throws IOException {
        System.setProperty(PluginConfig.REQUIRE_TOKEN_PROPERTY, value);
        unreadable(failure, path -> {
            List<String> warnings = new ArrayList<>();
            PluginConfig config = PluginConfig.load(warnings::add);
            assertAll(
                    () -> assertEquals(expected, config.isRequireToken()),
                    () -> assertEquals(PluginConfig.DEFAULT_PORT, config.getPort()),
                    () -> assertEquals(PluginConfig.DEFAULT_AUTO_START, config.isAutoStart()),
                    () -> assertEquals(PluginConfig.DEFAULT_LOG_LEVEL, config.getLogLevel()),
                    () -> assertEquals(1, warnings.size(), "Ошибка чтения не должна теряться при системном свойстве"),
                    () -> assertTrue(warnings.stream().anyMatch(w -> w.contains(path.toString())), warnings.toString()));
        });
    }

    @Test
    void missingFileKeepsDefaultsAndDoesNotWarn() throws IOException {
        Files.createDirectories(file.getParent());
        assertFalse(Files.exists(file, LinkOption.NOFOLLOW_LINKS), "Нет ни файла, ни символической ссылки");
        List<String> warnings = new ArrayList<>();
        PluginConfig config = PluginConfig.load(warnings::add);
        assertAll(
                () -> assertFalse(config.isRequireToken()),
                () -> assertEquals(PluginConfig.DEFAULT_PORT, config.getPort()),
                () -> assertEquals(PluginConfig.DEFAULT_AUTO_START, config.isAutoStart()),
                () -> assertEquals(PluginConfig.DEFAULT_LOG_LEVEL, config.getLogLevel()),
                () -> assertTrue(warnings.isEmpty(), warnings.toString()));
    }

    @Test
    void readableFileKeepsAllSettingsAndSystemPropertyPrecedence() throws IOException {
        Files.createDirectories(file.getParent());
        Files.write(file, ("sh3d.mcp.port=12345\nsh3d.mcp.autoStart=false\n"
                + "sh3d.mcp.logLevel=FINE\nsh3d.mcp.requireToken= TrUe \n")
                .getBytes(StandardCharsets.ISO_8859_1));
        List<String> warnings = new ArrayList<>();
        PluginConfig config = PluginConfig.load(warnings::add);
        assertAll(() -> assertTrue(config.isRequireToken()), () -> assertEquals(12345, config.getPort()),
                () -> assertFalse(config.isAutoStart()), () -> assertEquals("FINE", config.getLogLevel()),
                () -> assertTrue(warnings.isEmpty(), warnings.toString()));
        System.setProperty(PluginConfig.REQUIRE_TOKEN_PROPERTY, "false");
        assertFalse(PluginConfig.load(warnings::add).isRequireToken());
        assertTrue(warnings.isEmpty(), warnings.toString());
    }
}
