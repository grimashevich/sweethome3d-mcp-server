package com.sh3d.mcp.command.handler;

import com.eteks.sweethome3d.model.Home;
import com.eteks.sweethome3d.model.Label;
import com.sh3d.mcp.bridge.HomeAccessor;
import com.sh3d.mcp.bridge.SafeHomeReader;
import com.sh3d.mcp.protocol.Response;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;

import java.io.FilterInputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.ClosedByInterruptException;
import java.nio.file.Files;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static com.sh3d.mcp.command.handler.TestFixtures.makeRequest;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;

/**
 * Сторож прерывания копии в {@code save_home} для JDK 11/17. Плагин исполняет JRE 8 из комплекта Sweet Home 3D: там
 * потоки {@code Files.newInputStream}/{@code Files.newOutputStream} идут через прерываемый канал — прерванный поток
 * закрывает канал, цель уже усечена, прежнее сохранение потеряно. С JDK 9 эти потоки непрерываемы
 * ({@code FileSystemProvider} помечает канал), поэтому {@link SaveHomeDestinationWriteTest} ловит возврат к ним
 * только на JDK 8. Здесь семантика JRE 8 воспроизводится на любом JDK: потоки {@code Files} становятся прерываемыми,
 * как там, и проверяется наблюдаемое — копия дописана целиком, флаг прерывания сохранён. Прочие прерываемые пути
 * ({@code FileChannel.open}, {@code getChannel()}, {@code Channels.newOutputStream(FileChannel)}) прерываемы и на
 * JDK 11+ сами по себе.
 */
class SaveHomeInterruptJre8GuardTest {

    @TempDir
    Path dir;

    /** Как {@code sun.nio.ch.ChannelOutputStream} JRE 8: при прерванном потоке канал закрывается. */
    private static OutputStream interruptibleAsOnJre8(OutputStream real) {
        return new FilterOutputStream(real) {
            private void begin() throws IOException {
                if (Thread.currentThread().isInterrupted()) {
                    out.close();
                    throw new ClosedByInterruptException();
                }
            }

            @Override
            public void write(int b) throws IOException {
                begin();
                out.write(b);
            }

            @Override
            public void write(byte[] b, int off, int len) throws IOException {
                begin();
                out.write(b, off, len);
            }
        };
    }

    /** Как {@code sun.nio.ch.ChannelInputStream} JRE 8. */
    private static InputStream interruptibleAsOnJre8(InputStream real) {
        return new FilterInputStream(real) {
            private void begin() throws IOException {
                if (Thread.currentThread().isInterrupted()) {
                    in.close();
                    throw new ClosedByInterruptException();
                }
            }

            @Override
            public int read() throws IOException {
                begin();
                return in.read();
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                begin();
                return in.read(b, off, len);
            }
        };
    }

    /** Включает семантику JRE 8 для потоков {@code Files} в текущем потоке (статическая заглушка Mockito). */
    private static MockedStatic<Files> jre8FileStreams() {
        MockedStatic<Files> files = mockStatic(Files.class, CALLS_REAL_METHODS);
        files.when(() -> Files.newOutputStream(any(Path.class), any(OpenOption[].class)))
                .thenAnswer(invocation -> interruptibleAsOnJre8((OutputStream) invocation.callRealMethod()));
        files.when(() -> Files.newInputStream(any(Path.class), any(OpenOption[].class)))
                .thenAnswer(invocation -> interruptibleAsOnJre8((InputStream) invocation.callRealMethod()));
        return files;
    }

    // Сторож не пустой: под эмуляцией прерванная запись через Files усекает цель и падает, как на JRE 8.
    @Test
    void emulationMakesFilesStreamsInterruptibleAsOnJre8() throws Exception {
        Path previous = Files.write(dir.resolve("previous.bin"), new byte[] {1, 2, 3});
        byte[] data = new byte[16 * 1024];
        try (MockedStatic<Files> ignored = jre8FileStreams()) {
            Thread.currentThread().interrupt();
            try {
                assertThrows(ClosedByInterruptException.class, () -> Files.write(previous, data));
                assertThrows(ClosedByInterruptException.class, () -> {
                    try (OutputStream out = Files.newOutputStream(previous)) {
                        out.write(data);
                    }
                });
                assertThrows(ClosedByInterruptException.class, () -> {
                    try (InputStream in = Files.newInputStream(previous)) {
                        in.read(new byte[16]);
                    }
                });
            } finally {
                Thread.interrupted();
            }
        }
        assertEquals(0, Files.size(previous), "on JRE 8 the interrupted write leaves the target truncated");
    }

    // Сценарий прерванной копии под семантикой JRE 8: копия в файл пользователя дописана целиком, флаг
    // прерывания не съеден, временный файл удалён, сохранение засчитано.
    @Test
    void interruptedCopyWritesTheWholeArchiveUnderJre8StreamSemantics() throws Exception {
        Path file = Files.write(dir.resolve("interrupted.sh3d"), new byte[] {1, 2, 3});
        byte[] noise = new byte[32 * 1024];
        new Random(7).nextBytes(noise);
        String label = Base64.getEncoder().encodeToString(noise);
        Home home = new Home();
        home.addLabel(new Label(label, 0, 0));
        home.setName("previous-name");
        home.setModified(true);
        HomeAccessor accessor = new HomeAccessor(home, null);
        AtomicReference<byte[]> expected = new AtomicReference<>();
        AtomicReference<Path> temporary = new AtomicReference<>();
        AtomicBoolean interruptedAfterCopy = new AtomicBoolean();
        SaveHomeHandler handler = new SaveHomeHandler() {
            @Override
            void copyToDestination(Path pendingSave, Path destination) throws IOException {
                temporary.set(pendingSave);
                expected.set(Files.readAllBytes(pendingSave));
                Thread.currentThread().interrupt();
                try {
                    super.copyToDestination(pendingSave, destination);
                    interruptedAfterCopy.set(Thread.currentThread().isInterrupted());
                } finally {
                    // под проверкой только копия в цель; дальше обновление сцены идёт через EDT
                    Thread.interrupted();
                }
            }
        };

        Response response;
        try (MockedStatic<Files> ignored = jre8FileStreams()) {
            response = handler.execute(makeRequest("save_home", "filePath", file.toString()), accessor);
        }

        assertNotNull(expected.get(), "precondition: the destination copy ran");
        assertTrue(expected.get().length > 8192, "exercise a copy larger than one buffer");
        assertArrayEquals(expected.get(), Files.readAllBytes(file),
                "the validated archive must be copied in full despite the interrupt (JRE 8 semantics)");
        assertTrue(response.isOk(), response.getMessage());
        assertTrue(interruptedAfterCopy.get(), "copying must not consume the interrupt flag");
        assertEquals(label, SafeHomeReader.read(file).getLabels().iterator().next().getText());
        assertFalse(Files.exists(temporary.get()), "temporary saves must be removed after an interrupted copy");
    }
}
