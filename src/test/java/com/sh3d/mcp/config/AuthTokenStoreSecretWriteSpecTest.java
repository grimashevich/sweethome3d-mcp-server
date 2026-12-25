package com.sh3d.mcp.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;

/**
 * Javadoc {@code AuthTokenStore}: секрет пишется во временный файл, созданный с правами 0600, «so the secret
 * is never readable by others at any point». Проверяется в момент записи: каждый файл, куда пишется токен или
 * заголовок с ним, в этот момент уже имеет права 0600. Конечные права 0600 проверяют другие тесты; здесь — окно
 * между созданием файла и ограничением прав (POSIX; ветка ACL исполняется только на Windows). Запись наблюдается на входе в {@code java.nio.file.Files} — тем же способом, каким её делает код.
 */
class AuthTokenStoreSecretWriteSpecTest {

    private static final Set<PosixFilePermission> OWNER_ONLY = PosixFilePermissions.fromString("rw-------");

    @TempDir
    Path dir;

    /** Права файла сразу после открытия на запись (до записи через поток) или после записи целиком. */
    private static final class Observed {
        final String file;
        final Set<PosixFilePermission> permissions;

        Observed(Path file) throws IOException {
            this.file = file.getFileName().toString();
            this.permissions = Files.getPosixFilePermissions(file);
        }

        @Override
        public String toString() {
            return file + " " + PosixFilePermissions.toString(permissions);
        }
    }

    private List<Observed> observeSecretWrites(IoAction action) throws Exception {
        List<Observed> writes = Collections.synchronizedList(new ArrayList<>());
        try (MockedStatic<Files> files = mockStatic(Files.class, CALLS_REAL_METHODS)) {
            files.when(() -> Files.write(any(Path.class), any(byte[].class), any(OpenOption[].class)))
                    .thenAnswer(invocation -> {
                        Path path = invocation.getArgument(0);
                        Object result = invocation.callRealMethod();
                        if (path.toAbsolutePath().startsWith(dir.toAbsolutePath())) {
                            writes.add(new Observed(path));
                        }
                        return result;
                    });
            files.when(() -> Files.newOutputStream(any(Path.class), any(OpenOption[].class)))
                    .thenAnswer(invocation -> {
                        Path path = invocation.getArgument(0);
                        OutputStream out = (OutputStream) invocation.callRealMethod();
                        if (path.toAbsolutePath().startsWith(dir.toAbsolutePath())) {
                            writes.add(new Observed(path));
                        }
                        return out;
                    });
            action.run();
        }
        return writes;
    }

    @FunctionalInterface
    private interface IoAction {
        void run() throws IOException;
    }

    private static void assertOwnerOnlyAtEveryWrite(List<Observed> writes, int minimum) {
        assertTrue(writes.size() >= minimum, "expected the token and headers files to be written through "
                + "java.nio.file.Files (the observation point); seen: " + writes);
        for (Observed write : writes) {
            assertTrue(OWNER_ONLY.containsAll(write.permissions),
                    "secret written into a file readable by others: " + write + " (all writes: " + writes + ")");
        }
    }

    // Новый токен: оба файла (токен и заголовки) пишутся только в файлы с правами 0600.
    @Test
    void newTokenIsWrittenOnlyIntoOwnerOnlyFiles() throws Exception {
        assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"), "requires POSIX");
        Path token = dir.resolve("sh3d-mcp.token");

        List<Observed> writes = observeSecretWrites(() -> AuthTokenStore.loadOrCreate(token));

        assertOwnerOnlyAtEveryWrite(writes, 2);
    }

    // Смена токена и перечитывание существующего (файл заголовков переписывается) — так же.
    @Test
    void rotationAndReloadWriteOnlyIntoOwnerOnlyFiles() throws Exception {
        assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"), "requires POSIX");
        Path token = dir.resolve("sh3d-mcp.token");
        AuthTokenStore store = AuthTokenStore.loadOrCreate(token);

        List<Observed> rotation = observeSecretWrites(store::rotate);
        List<Observed> reload = observeSecretWrites(() -> AuthTokenStore.loadOrCreate(token));

        assertOwnerOnlyAtEveryWrite(rotation, 2);
        assertOwnerOnlyAtEveryWrite(reload, 1);
    }
}
