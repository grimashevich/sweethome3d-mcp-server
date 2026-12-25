package com.sh3d.mcp.bridge;

import com.eteks.sweethome3d.io.HomeFileRecorder;
import com.eteks.sweethome3d.model.Home;
import com.eteks.sweethome3d.model.Label;
import com.sh3d.mcp.command.handler.LoadHomeHandler;
import com.sh3d.mcp.protocol.Request;
import com.sh3d.mcp.protocol.Response;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * {@code load_home} загружает проверенную копию, а не исходный путь повторно: подмена исходного файла после того,
 * как копия снята (другим домом или FIFO), не влияет на загруженное и не вешает чтение; FIFO как источник —
 * отказ без зависания. Подмена делается в точке наблюдения {@link SafeHomeReader#read(Path, Consumer)} — после
 * копии, до проверки и загрузки.
 */
class SafeHomeReaderCheckedCopySpecTest {

    private static final long TIMEOUT_SECONDS = 15;

    @TempDir
    Path dir;

    private static void writeHome(Path file, String label) throws Exception {
        Home home = new Home();
        home.addLabel(new Label(label, 0, 0));
        new HomeFileRecorder(0, false, null, false, true).writeHome(home, file.toString());
    }

    private static List<String> labels(Home home) {
        List<String> texts = new ArrayList<>();
        for (Label label : home.getLabels()) {
            texts.add(label.getText());
        }
        return texts;
    }

    /** Создаёт FIFO; там, где {@code mkfifo} нет, тест пропускается. */
    private static void mkfifo(Path path) throws Exception {
        Process process;
        try {
            process = new ProcessBuilder("mkfifo", path.toString()).redirectErrorStream(true).start();
        } catch (IOException e) {
            assumeTrue(false, "mkfifo is not available: " + e.getMessage());
            return;
        }
        try {
            assertTrue(process.waitFor(5, TimeUnit.SECONDS), "mkfifo timed out");
            assumeTrue(process.exitValue() == 0, "mkfifo failed");
        } finally {
            process.destroyForcibly();
            process.waitFor();
        }
    }

    /**
     * Выполняет действие в отдельном потоке с пределом времени. Если поток повис на открытии FIFO, открывает её
     * на чтение и запись (на Linux это не блокирует) — читатель получает конец данных, поток не остаётся висеть.
     */
    private static <T> T withinTimeout(Callable<T> action, Path fifo) throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "fifo-reader");
            t.setDaemon(true);
            return t;
        });
        Future<T> future = executor.submit(action);
        try {
            return future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof Exception) {
                throw (Exception) e.getCause();
            }
            throw new AssertionError(e.getCause());
        } catch (TimeoutException e) {
            for (int i = 0; i < 50 && !future.isDone(); i++) {
                try (RandomAccessFile unblock = new RandomAccessFile(fifo.toFile(), "rw")) {
                    unblock.getFD();
                } catch (IOException ignored) {
                    // FIFO уже удалена или заменена — поток, значит, не на ней
                }
                Thread.sleep(100);
            }
            future.cancel(true);
            throw new AssertionError("reading blocked on the FIFO at " + fifo + " for " + TIMEOUT_SECONDS + " s");
        } finally {
            executor.shutdownNow();
        }
    }

    // Источник подменён другим домом после копии — на месте (тот же inode) или переименованием поверх:
    // загружается проверенная копия, т. е. исходный дом.
    @ParameterizedTest(name = "in place={0}")
    @ValueSource(booleans = {true, false})
    void sourceReplacedByAnotherHomeAfterCopyDoesNotChangeWhatIsLoaded(boolean inPlace) throws Exception {
        Path source = dir.resolve("source.sh3d");
        Path other = dir.resolve("other.sh3d");
        writeHome(source, "checked");
        writeHome(other, "substituted");
        List<Path> observed = new ArrayList<>();

        Home loaded = SafeHomeReader.read(source, copy -> {
            observed.add(copy);
            try {
                if (inPlace) {
                    Files.write(source, Files.readAllBytes(other));
                } else {
                    Files.move(other, source, StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (IOException e) {
                throw new AssertionError(e);
            }
        });

        assertEquals(1, observed.size(), "precondition: the copy was observed once");
        assertNotEquals(source.toAbsolutePath(), observed.get(0).toAbsolutePath(),
                "precondition: the reader works on a copy");
        assertEquals(List.of("checked"), labels(loaded), "the loaded home must be the checked copy");
    }

    // Источник заменён на FIFO после копии: загрузка не открывает исходный путь снова — не виснет и даёт
    // проверенный дом.
    @Test
    void sourceReplacedByFifoAfterCopyLoadsTheCheckedCopyWithoutBlocking() throws Exception {
        Path source = dir.resolve("source.sh3d");
        writeHome(source, "checked");
        // mkfifo проверяется заранее: в точке наблюдения пропуск теста уже не сработает
        Path probe = dir.resolve("probe.fifo");
        mkfifo(probe);
        Files.delete(probe);

        Home loaded = withinTimeout(() -> SafeHomeReader.read(source, copy -> {
            try {
                Files.delete(source);
                mkfifo(source);
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        }), source);

        assertTrue(Files.exists(source) && !Files.isRegularFile(source), "precondition: the source is a FIFO now");
        assertEquals(List.of("checked"), labels(loaded));
    }

    // FIFO как источник (напрямую или через символическую ссылку): load_home отказывает без зависания,
    // сцена не меняется.
    @ParameterizedTest(name = "via symlink={0}")
    @ValueSource(booleans = {false, true})
    void loadHomeRefusesAFifoWithoutBlockingAndKeepsTheScene(boolean viaSymlink) throws Exception {
        Path fifo = dir.resolve("source.fifo");
        mkfifo(fifo);
        Path requested = fifo;
        if (viaSymlink) {
            requested = dir.resolve("link.sh3d");
            try {
                Files.createSymbolicLink(requested, fifo);
            } catch (UnsupportedOperationException | IOException e) {
                assumeTrue(false, "symbolic links are not available: " + e.getMessage());
            }
        }
        Home home = new Home();
        home.addLabel(new Label("scene", 0, 0));
        home.setName("unchanged");
        home.setModified(true);
        HomeAccessor accessor = new HomeAccessor(home, null);
        Request request = new Request("load_home", Map.of("filePath", requested.toString()));

        Response response = withinTimeout(() -> new LoadHomeHandler().execute(request, accessor), fifo);

        assertTrue(response.isError(), "a FIFO must be refused");
        assertTrue(String.valueOf(response.getMessage()).startsWith("Refused to load file: "), response.getMessage());
        accessor.runOnEDT(() -> {
            assertEquals(List.of("scene"), labels(home));
            assertEquals("unchanged", home.getName());
            assertTrue(home.isModified());
            return null;
        });
    }
}
