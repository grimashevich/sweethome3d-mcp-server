package com.sh3d.mcp.http;

import com.sh3d.mcp.http.SpecHttpSupport.Fixture;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

import static com.sh3d.mcp.http.SpecHttpSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code setRequireToken(false)} при уже выключенном токене ничего не делает с файлами токена: не создаёт, не
 * удаляет, не переписывает (содержимое, время изменения, права).
 */
class TokenOffSwitchSpecTest {

    private static final String VALID_TOKEN = "AbCdEfGhIjKlMnOpQrStUvWxYz0123456789-_abcde";
    private static final FileTime OLD = FileTime.fromMillis(1_500_000_000_000L);

    @TempDir
    Path dir;

    private static boolean posix() {
        return FileSystems.getDefault().supportedFileAttributeViews().contains("posix");
    }

    /** Снимок каталога: имя файла → содержимое, время изменения, права. */
    private static Map<String, String> snapshot(Path dir) throws IOException {
        Map<String, String> state = new TreeMap<>();
        try (Stream<Path> files = Files.list(dir)) {
            for (Path p : (Iterable<Path>) files::iterator) {
                String perms = posix() ? PosixFilePermissions.toString(Files.getPosixFilePermissions(p)) : "-";
                state.put(p.getFileName().toString(), new String(Files.readAllBytes(p), StandardCharsets.US_ASCII)
                        + " | " + Files.getLastModifiedTime(p).toMillis() + " | " + perms);
            }
        }
        return state;
    }

    /** Файлы токена «как оставил пользователь»: не в такт друг другу, старое время, права шире 0600. */
    private void writeForeignTokenFiles() throws IOException {
        Path token = dir.resolve(TOKEN_FILE);
        Path headers = dir.resolve(HEADERS_FILE);
        Files.write(token, (VALID_TOKEN + "\n").getBytes(StandardCharsets.US_ASCII));
        // заведомо не в такт файлу токена: «починка» сервером означает, что он его тронул
        Files.write(headers, "Authorization: Bearer stale\n".getBytes(StandardCharsets.US_ASCII));
        age(token, headers);
        if (posix()) {
            Files.setPosixFilePermissions(token, PosixFilePermissions.fromString("rw-r--r--"));
            Files.setPosixFilePermissions(headers, PosixFilePermissions.fromString("rw-r--r--"));
        }
    }

    private static void age(Path... paths) throws IOException {
        for (Path p : paths) {
            Files.setLastModifiedTime(p, OLD);
        }
    }

    // Нет файлов, токен выключен: повторное выключение (до запуска и на работающем сервере) их не создаёт.
    @ParameterizedTest(name = "started={0}")
    @ValueSource(booleans = {false, true})
    void disablingWhileAlreadyOffCreatesNoTokenFiles(boolean started) throws Exception {
        HttpMcpServer server = newServer(config(findFreePort(), dir.resolve(TOKEN_FILE), false), new RecordingTool());
        if (started) {
            server.start();
            awaitRunning(server);
        }
        try {
            server.setRequireToken(false);
            server.setRequireToken(false);

            assertFalse(server.isRequireToken());
            assertEquals(new TreeMap<String, String>(), snapshot(dir), "no file may appear while the token stays off");
        } finally {
            server.stop();
        }
    }

    // Файлы есть (остались с прошлого включения), токен выключен: выключение их не читает «с починкой»,
    // не переписывает и не удаляет.
    @ParameterizedTest(name = "started={0}")
    @ValueSource(booleans = {false, true})
    void disablingWhileAlreadyOffLeavesExistingTokenFilesUntouched(boolean started) throws Exception {
        writeForeignTokenFiles();
        Map<String, String> before = snapshot(dir);
        HttpMcpServer server = newServer(config(findFreePort(), dir.resolve(TOKEN_FILE), false), new RecordingTool());
        if (started) {
            server.start();
            awaitRunning(server);
        }
        try {
            server.setRequireToken(false);
            server.setRequireToken(false);

            assertFalse(server.isRequireToken());
            assertEquals(before, snapshot(dir), "token files must stay exactly as they were");
        } finally {
            server.stop();
        }
    }

    // Токен был включён и выключен; повторное выключение уже выключенного режима файлы не трогает.
    @ParameterizedTest(name = "started={0}")
    @ValueSource(booleans = {false, true})
    void disablingAgainAfterTurningOffLeavesTheFilesAsTheyAre(boolean started) throws Exception {
        Fixture f = null;
        HttpMcpServer server;
        if (started) {
            f = start(dir, true);
            server = f.server;
        } else {
            server = newServer(config(findFreePort(), dir.resolve(TOKEN_FILE), true), new RecordingTool());
        }
        try {
            server.setRequireToken(false);
            assertFalse(server.isRequireToken());
            // файлы после первого выключения — «как оставил пользователь»
            Path headers = dir.resolve(HEADERS_FILE);
            assertTrue(Files.exists(headers), "precondition: the token was on, so its files exist");
            Files.write(headers, "Authorization: Bearer stale\n".getBytes(StandardCharsets.US_ASCII));
            age(dir.resolve(TOKEN_FILE), headers);
            Map<String, String> before = snapshot(dir);

            server.setRequireToken(false);

            assertEquals(before, snapshot(dir), "switching off an already disabled token must not touch its files");
        } finally {
            if (f != null) {
                f.close();
            } else {
                server.stop();
            }
        }
    }
}
