package com.sh3d.mcp.command.handler;

import com.eteks.sweethome3d.model.Camera;
import com.eteks.sweethome3d.model.Home;
import com.eteks.sweethome3d.model.UserPreferences;
import com.sh3d.mcp.bridge.HomeAccessor;
import com.sh3d.mcp.command.util.CameraPath;
import com.sh3d.mcp.command.util.VideoWriter;
import com.sh3d.mcp.protocol.Request;
import com.sh3d.mcp.protocol.Response;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.sh3d.mcp.command.handler.TestFixtures.createAccessor;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Output-safety contract of export_video and VideoWriter: an existing movie or frame sequence is user data
 * and must survive a failed or cancelled export byte for byte; new output appears only after a successful
 * render; invalid input is a clean error before the renderer opens; a frames-only export needs no JMF.
 */
class VideoExportHardeningSpecTest {

    private static final byte[] MOVIE_SENTINEL =
            "EXISTING-MOVIE-DATA-SENTINEL".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] NOTES_SENTINEL =
            "EXISTING-NOTES-SENTINEL".getBytes(StandardCharsets.US_ASCII);
    private static final int WIDTH = 64;
    private static final int HEIGHT = 48;

    @TempDir
    Path dir;

    // --- fixtures ---

    /** A 40 cm straight path at 1 m/s and 25 fps: 11 frames. */
    private static List<Camera> elevenFrames() {
        return CameraPath.frames(Arrays.asList(
                new Camera(0, 0, 170, 0, 0, 1), new Camera(40, 0, 170, 0, 0, 1)), 1f, 25, false);
    }

    private static List<Object> keyframes40cm() {
        return Arrays.asList(params("x", 0, "y", 0), params("x", 40, "y", 0));
    }

    private static Map<String, Object> params(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    private static Response run(ExportVideoHandler handler, Map<String, Object> params) {
        return handler.execute(new Request("export_video", params), createAccessor(new Home()));
    }

    private static Response status(ExportVideoHandler handler, Object... kv) {
        return new ExportVideoStatusHandler(handler).execute(new Request("export_video_status", params(kv)), null);
    }

    /** Stand-in for the Java 3D renderer: a solid colour per frame. */
    private static VideoWriter.FrameRenderer solidFrames() {
        BufferedImage image = new BufferedImage(WIDTH, HEIGHT, BufferedImage.TYPE_INT_RGB);
        return camera -> {
            Graphics2D g = image.createGraphics();
            g.setColor(new Color(Math.round(camera.getX()) % 256, 80, 160));
            g.fillRect(0, 0, WIDTH, HEIGHT);
            g.dispose();
            return image;
        };
    }

    /** Renders solid frames until frame {@code failOn}, then fails. */
    private static VideoWriter.FrameRenderer failingAt(int failOn) {
        VideoWriter.FrameRenderer solid = solidFrames();
        AtomicInteger renders = new AtomicInteger();
        return camera -> {
            if (renders.incrementAndGet() == failOn) {
                throw new IOException("rendering failed on frame " + failOn);
            }
            return solid.render(camera);
        };
    }

    /** Renders solid frames, blocking inside frame {@code gateOn} until {@code release} opens. */
    private static VideoWriter.FrameRenderer gatedAt(int gateOn, CountDownLatch reached, CountDownLatch release) {
        VideoWriter.FrameRenderer solid = solidFrames();
        AtomicInteger renders = new AtomicInteger();
        return camera -> {
            if (renders.incrementAndGet() == gateOn) {
                reached.countDown();
                try {
                    if (!release.await(20, TimeUnit.SECONDS)) {
                        throw new IOException("the test never released frame " + gateOn);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("interrupted at frame " + gateOn, e);
                }
            }
            return solid.render(camera);
        };
    }

    /** Counts renderer openings: validation errors must happen before the renderer is touched. */
    private static final class CountingFactory implements ExportVideoHandler.RendererFactory {
        final AtomicInteger opens = new AtomicInteger();

        @Override
        public VideoWriter.FrameRenderer open(Home home, UserPreferences preferences, int width, int height,
                                              boolean best) {
            opens.incrementAndGet();
            return solidFrames();
        }
    }

    private Path existingMovie() throws IOException {
        Path movie = dir.resolve("tour.mov");
        Files.write(movie, MOVIE_SENTINEL);
        return movie;
    }

    private static void assertMovieUntouched(Path movie) throws IOException {
        assertTrue(Files.isRegularFile(movie), "the existing movie must survive: " + movie);
        assertArrayEquals(MOVIE_SENTINEL, Files.readAllBytes(movie), "the existing movie must keep its bytes");
    }

    /** Twenty old frames and an unrelated notes file, as left by an earlier, longer export. */
    private Path oldFrames() throws IOException {
        Path frames = dir.resolve("frames");
        Files.createDirectories(frames);
        for (int i = 1; i <= 20; i++) {
            Files.write(framePath(frames, i), oldFrameBytes(i));
        }
        Files.write(frames.resolve("notes.txt"), NOTES_SENTINEL);
        return frames;
    }

    private static Path framePath(Path frames, int index) {
        return frames.resolve(String.format(Locale.ROOT, "frame_%05d.jpg", index));
    }

    private static byte[] oldFrameBytes(int index) {
        return ("OLD-FRAME-SENTINEL-" + index).getBytes(StandardCharsets.US_ASCII);
    }

    private static void assertOldFramesUntouched(Path frames) throws IOException {
        for (int i = 1; i <= 20; i++) {
            Path frame = framePath(frames, i);
            assertTrue(Files.isRegularFile(frame), "the old frame must survive: " + frame);
            assertArrayEquals(oldFrameBytes(i), Files.readAllBytes(frame),
                    "the old frame must keep its bytes: " + frame);
        }
        assertArrayEquals(NOTES_SENTINEL, Files.readAllBytes(frames.resolve("notes.txt")),
                "notes.txt must keep its bytes");
        assertNoLeftovers(frames);
    }

    /** No staging directories or muxer temporaries may remain after an export, successful or not. */
    private static void assertNoLeftovers(Path directory) throws IOException {
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(directory)) {
            for (Path entry : entries) {
                String name = entry.getFileName().toString();
                assertFalse(name.startsWith(".sh3d-"), "leftover staging entry: " + name);
                assertFalse(name.endsWith(".tmp"), "leftover temporary file: " + name);
                assertFalse(name.contains(".nonstreamable"), "leftover temporary file: " + name);
            }
        }
    }

    private static List<String> entryNames(Path directory) throws IOException {
        List<String> names = new ArrayList<>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(directory)) {
            for (Path entry : entries) {
                names.add(entry.getFileName().toString());
            }
        }
        Collections.sort(names);
        return names;
    }

    // --- an existing movie survives failures ---

    @Test
    @Timeout(30)
    void firstFrameFailureKeepsTheExistingMovie() throws IOException {
        Path movie = existingMovie();

        assertThrows(IOException.class, () ->
                VideoWriter.encode(elevenFrames(), failingAt(1), WIDTH, HEIGHT, 25, movie, null));

        assertMovieUntouched(movie);
        assertNoLeftovers(dir);
    }

    @Test
    @Timeout(30)
    void firstFrameFailureKeepsTheExistingMovieThroughTheHandler() throws IOException {
        Path movie = existingMovie();
        ExportVideoHandler handler = new ExportVideoHandler((home, preferences, width, height, best) -> failingAt(1));

        Response r = run(handler, params("keyframes", keyframes40cm(), "speed", 1,
                "width", WIDTH, "height", HEIGHT, "filePath", movie.toString()));

        assertTrue(r.isError(), r.getMessage());
        assertMovieUntouched(movie);
        assertNoLeftovers(dir);
    }

    @Test
    @Timeout(30)
    void midRenderFailureKeepsTheExistingMovie() throws IOException {
        Path movie = existingMovie();

        assertThrows(IOException.class, () ->
                VideoWriter.encode(elevenFrames(), failingAt(4), WIDTH, HEIGHT, 25, movie, null));

        assertMovieUntouched(movie);
        assertNoLeftovers(dir);
    }

    @Test
    @Timeout(30)
    void midRenderFailureKeepsTheExistingMovieThroughTheHandler() throws IOException {
        Path movie = existingMovie();
        ExportVideoHandler handler = new ExportVideoHandler((home, preferences, width, height, best) -> failingAt(4));

        Response r = run(handler, params("keyframes", keyframes40cm(), "speed", 1,
                "width", WIDTH, "height", HEIGHT, "filePath", movie.toString()));

        assertTrue(r.isError(), r.getMessage());
        assertMovieUntouched(movie);
        assertNoLeftovers(dir);
    }

    @Test
    @Timeout(60)
    void cancelMidRenderKeepsTheExistingMovie() throws Exception {
        Path movie = existingMovie();
        CountDownLatch reached = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExportVideoHandler handler = new ExportVideoHandler(
                (home, preferences, width, height, best) -> gatedAt(4, reached, release));

        Response started = run(handler, params("keyframes", keyframes40cm(), "speed", 1,
                "width", WIDTH, "height", HEIGHT, "filePath", movie.toString(), "waitSec", 0));
        assertTrue(started.isOk(), started.getMessage());
        assertEquals("rendering", started.getData().get("state"));
        String jobId = (String) started.getData().get("jobId");

        assertTrue(reached.await(10, TimeUnit.SECONDS), "the render must reach frame 4");
        Response cancelling = status(handler, "jobId", jobId, "cancel", true, "waitSec", 0);
        assertEquals("cancelling", cancelling.getData().get("state"));
        release.countDown();

        Response finished = status(handler, "jobId", jobId, "waitSec", 30);
        assertTrue(finished.isOk(), finished.getMessage());
        assertEquals("cancelled", finished.getData().get("state"));
        assertMovieUntouched(movie);
        assertNoLeftovers(dir);
    }

    @Test
    @Timeout(60)
    void successfulExportReplacesTheExistingMovieWithAValidQuickTime() throws IOException {
        Path movie = existingMovie();
        ExportVideoHandler handler = new ExportVideoHandler((home, preferences, width, height, best) -> solidFrames());

        Response r = run(handler, params("keyframes", keyframes40cm(), "speed", 1,
                "width", WIDTH, "height", HEIGHT, "filePath", movie.toString()));

        assertTrue(r.isOk(), r.getMessage());
        assertEquals("done", r.getData().get("state"));
        byte[] bytes = Files.readAllBytes(movie);
        String atoms = new String(bytes, StandardCharsets.ISO_8859_1);
        assertTrue(atoms.contains("moov") && atoms.contains("mdat"), "not a QuickTime file");
        assertTrue(atoms.contains("jpeg"), "the video track should be Motion JPEG");
        assertEquals(Collections.singletonList("tour.mov"), entryNames(dir), "no temporary files may remain");
    }

    @Test
    @Timeout(30)
    void aDirectoryTargetIsRejectedAndTheDirectorySurvives() throws IOException {
        Path target = dir.resolve("tour.mov");
        Files.createDirectory(target);
        ExportVideoHandler handler = new ExportVideoHandler((home, preferences, width, height, best) -> solidFrames());

        Response r = run(handler, params("keyframes", keyframes40cm(), "speed", 1,
                "width", WIDTH, "height", HEIGHT, "filePath", target.toString()));

        assertTrue(r.isError(), "a directory is not a movie file");
        assertTrue(Files.isDirectory(target), "the directory must not be deleted");
        assertNoLeftovers(dir);
    }

    @Test
    @Timeout(30)
    void aSymlinkTargetIsRejectedWithoutTouchingLinkOrTarget() throws IOException {
        Path target = dir.resolve("real-movie.mov");
        Files.write(target, MOVIE_SENTINEL);
        Path link = dir.resolve("tour.mov");
        try {
            Files.createSymbolicLink(link, target);
        } catch (UnsupportedOperationException e) {
            Assumptions.abort("symbolic links are not supported on this filesystem");
        }
        ExportVideoHandler handler = new ExportVideoHandler((home, preferences, width, height, best) -> solidFrames());

        Response r = run(handler, params("keyframes", keyframes40cm(), "speed", 1,
                "width", WIDTH, "height", HEIGHT, "filePath", link.toString()));

        assertTrue(r.isError(), "a symbolic link is not a regular movie file");
        assertTrue(Files.isSymbolicLink(link), "the link must not be replaced");
        assertArrayEquals(MOVIE_SENTINEL, Files.readAllBytes(target), "the link target must keep its bytes");
    }

    // --- existing frames survive failures ---

    @Test
    @Timeout(30)
    void firstFrameFailureKeepsTheExistingFrames() throws IOException {
        Path frames = oldFrames();

        assertThrows(IOException.class, () ->
                VideoWriter.encode(elevenFrames(), failingAt(1), WIDTH, HEIGHT, 25, null, frames));

        assertOldFramesUntouched(frames);
    }

    @Test
    @Timeout(30)
    void midRenderFailureKeepsTheExistingFrames() throws IOException {
        Path frames = oldFrames();

        assertThrows(IOException.class, () ->
                VideoWriter.encode(elevenFrames(), failingAt(4), WIDTH, HEIGHT, 25, null, frames));

        assertOldFramesUntouched(frames);
    }

    @Test
    @Timeout(60)
    void cancelMidRenderKeepsTheExistingFrames() throws Exception {
        Path frames = oldFrames();
        CountDownLatch reached = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExportVideoHandler handler = new ExportVideoHandler(
                (home, preferences, width, height, best) -> gatedAt(4, reached, release));

        Response started = run(handler, params("keyframes", keyframes40cm(), "speed", 1,
                "width", WIDTH, "height", HEIGHT, "framesDir", frames.toString(), "waitSec", 0));
        assertTrue(started.isOk(), started.getMessage());
        assertEquals("rendering", started.getData().get("state"));
        String jobId = (String) started.getData().get("jobId");

        assertTrue(reached.await(10, TimeUnit.SECONDS), "the render must reach frame 4");
        Response cancelling = status(handler, "jobId", jobId, "cancel", true, "waitSec", 0);
        assertEquals("cancelling", cancelling.getData().get("state"));
        release.countDown();

        Response finished = status(handler, "jobId", jobId, "waitSec", 30);
        assertTrue(finished.isOk(), finished.getMessage());
        assertEquals("cancelled", finished.getData().get("state"));
        assertOldFramesUntouched(frames);
    }

    @Test
    @Timeout(30)
    void successfulExportPublishesNewFramesAndRemovesStaleOnes() throws IOException {
        Path frames = oldFrames();

        VideoWriter.encode(elevenFrames(), solidFrames(), WIDTH, HEIGHT, 25, null, frames);

        for (int i = 1; i <= 11; i++) {
            BufferedImage image = ImageIO.read(framePath(frames, i).toFile());
            assertNotNull(image, "frame " + i + " must be a readable JPEG");
            assertEquals(WIDTH, image.getWidth());
            assertEquals(HEIGHT, image.getHeight());
        }
        for (int i = 12; i <= 20; i++) {
            assertFalse(Files.exists(framePath(frames, i)), "stale frame " + i + " would end up in the video");
        }
        assertArrayEquals(NOTES_SENTINEL, Files.readAllBytes(frames.resolve("notes.txt")));
        assertNoLeftovers(frames);
        assertEquals(12, entryNames(frames).size(), "only the 11 new frames and notes.txt may remain");
    }

    @Test
    @Timeout(30)
    void aFileTargetForFramesIsRejectedAndTheFileSurvives() throws IOException {
        Path notADirectory = dir.resolve("frames");
        Files.write(notADirectory, NOTES_SENTINEL);
        ExportVideoHandler handler = new ExportVideoHandler((home, preferences, width, height, best) -> solidFrames());

        Response r = run(handler, params("keyframes", keyframes40cm(), "speed", 1,
                "width", WIDTH, "height", HEIGHT, "framesDir", notADirectory.toString()));

        assertTrue(r.isError(), "a regular file is not a frames directory");
        assertArrayEquals(NOTES_SENTINEL, Files.readAllBytes(notADirectory), "the file must keep its bytes");
    }

    @Test
    @Timeout(30)
    void aSymlinkFramesDirIsRejectedWithoutTouchingLinkOrTarget() throws IOException {
        Path targetDir = dir.resolve("target-frames");
        Files.createDirectory(targetDir);
        byte[] original = "existing-frame".getBytes(StandardCharsets.UTF_8);
        Path existingFrame = targetDir.resolve("frame_00012.jpg");
        Files.write(existingFrame, original);
        Path framesLink = dir.resolve("frames");
        try {
            Files.createSymbolicLink(framesLink, targetDir);
        } catch (UnsupportedOperationException e) {
            Assumptions.abort("symbolic links are not supported on this filesystem");
        }
        CountingFactory factory = new CountingFactory();
        ExportVideoHandler handler = new ExportVideoHandler(factory);

        Response r = run(handler, params("keyframes", keyframes40cm(), "speed", 1,
                "width", WIDTH, "height", HEIGHT, "framesDir", framesLink.toString()));

        assertTrue(r.isError(), "a symbolic link is not a frames directory");
        String message = String.valueOf(r.getMessage()).toLowerCase(Locale.ROOT);
        assertTrue(message.contains("framesdir") || message.contains("symbolic link")
                        || message.contains("directory"), r.getMessage());
        assertEquals(0, factory.opens.get(), "the renderer must not open for a symbolic-link framesDir");
        assertTrue(Files.isSymbolicLink(framesLink), "the link must not be replaced");
        assertTrue(Files.isRegularFile(existingFrame), "the existing frame must survive");
        assertArrayEquals(original, Files.readAllBytes(existingFrame), "the existing frame must keep its bytes");
        assertFalse(Files.exists(targetDir.resolve("frame_00001.jpg")), "no new frame may be published");
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(targetDir)) {
            for (Path entry : entries) {
                String name = entry.getFileName().toString();
                assertFalse(name.startsWith(".sh3d-frames-") || name.startsWith(".sh3d-backup-"),
                        "no staging directory may remain: " + name);
            }
        }
    }

    @Test
    @Timeout(30)
    void combinedMovieAndFramesFailureKeepsBothOldOutputs() throws IOException {
        Path movie = existingMovie();
        Path frames = oldFrames();

        assertThrows(IOException.class, () ->
                VideoWriter.encode(elevenFrames(), failingAt(4), WIDTH, HEIGHT, 25, movie, frames));

        assertMovieUntouched(movie);
        assertOldFramesUntouched(frames);
        assertNoLeftovers(dir);
    }

    @Test
    @Timeout(30)
    void aSubdirectoryNamedLikeAFrameSurvivesExport() throws IOException {
        Path frames = oldFrames();
        Path odd = frames.resolve("frame_00099.jpg");
        Files.createDirectory(odd);
        Files.write(odd.resolve("keep.txt"), NOTES_SENTINEL);

        VideoWriter.encode(elevenFrames(), solidFrames(), WIDTH, HEIGHT, 25, null, frames);

        assertTrue(Files.isDirectory(odd), "a directory named like a frame must not be deleted");
        assertArrayEquals(NOTES_SENTINEL, Files.readAllBytes(odd.resolve("keep.txt")));
        assertNotNull(ImageIO.read(framePath(frames, 11).toFile()), "the new frames must be published");
        assertFalse(Files.exists(framePath(frames, 12)), "stale frames must be removed");
        assertArrayEquals(NOTES_SENTINEL, Files.readAllBytes(frames.resolve("notes.txt")));
        assertNoLeftovers(frames);
    }

    // --- input validation happens before the renderer opens ---

    @Test
    @Timeout(30)
    void nonArrayKeyframesAreRejectedWithoutOpeningTheRenderer() {
        for (Object bad : Arrays.asList("bad", 123, Collections.singletonMap("x", 0))) {
            CountingFactory factory = new CountingFactory();
            ExportVideoHandler handler = new ExportVideoHandler(factory);
            Map<String, Object> params = params("keyframes", bad, "framesDir", dir.toString());

            Response r = assertDoesNotThrow(() -> run(handler, params),
                    "keyframes=" + bad + " must be a clean error, not a cast failure");

            assertTrue(r.isError(), "keyframes=" + bad);
            assertTrue(r.getMessage().contains("keyframes"), r.getMessage());
            assertEquals(0, factory.opens.get(), "the renderer must not open for keyframes=" + bad);
        }
    }

    @Test
    @Timeout(30)
    void nullSpeedIsTreatedAsAnAbsentSpeed() {
        Home home = new Home();
        List<Object> keyframes = keyframes40cm();
        ExportVideoHandler handler = new ExportVideoHandler(new CountingFactory());
        Map<String, Object> params = params("keyframes", keyframes, "speed", null,
                "width", WIDTH, "height", HEIGHT, "framesDir", dir.toString());

        Response r = assertDoesNotThrow(() ->
                        handler.execute(new Request("export_video", params), new HomeAccessor(home, null)),
                "speed=null must act like an absent speed");

        assertTrue(r.isOk(), r.getMessage());
        assertEquals("done", r.getData().get("state"));
        long expected = CameraPath.frameCount(ExportVideoHandler.parseKeyframes(keyframes, home.getCamera()),
                home.getEnvironment().getVideoSpeed(), 25);
        assertEquals((int) expected, ((Number) r.getData().get("frameCount")).intValue(),
                "the home's video speed must be used");
    }

    @Test
    @Timeout(30)
    void nullDurationSecIsTreatedAsAnAbsentDuration() {
        Home home = new Home();
        List<Object> keyframes = keyframes40cm();
        ExportVideoHandler handler = new ExportVideoHandler(new CountingFactory());
        Map<String, Object> params = params("keyframes", keyframes, "durationSec", null,
                "width", WIDTH, "height", HEIGHT, "framesDir", dir.toString());

        Response r = assertDoesNotThrow(() ->
                        handler.execute(new Request("export_video", params), new HomeAccessor(home, null)),
                "durationSec=null must act like an absent durationSec");

        assertTrue(r.isOk(), r.getMessage());
        assertEquals("done", r.getData().get("state"));
        long expected = CameraPath.frameCount(ExportVideoHandler.parseKeyframes(keyframes, home.getCamera()),
                home.getEnvironment().getVideoSpeed(), 25);
        assertEquals((int) expected, ((Number) r.getData().get("frameCount")).intValue(),
                "the home's video speed must be used");
    }

    @Test
    @Timeout(30)
    void outOfRangeFovIsRejectedBeforeOpeningTheRenderer() {
        for (int fov : new int[] {0, -10, 180, 200}) {
            CountingFactory factory = new CountingFactory();
            ExportVideoHandler handler = new ExportVideoHandler(factory);

            Response r = run(handler, params("keyframes", Arrays.asList(
                    params("x", 0, "y", 0, "fov", fov), params("x", 40, "y", 0, "fov", fov)),
                    "speed", 1, "width", WIDTH, "height", HEIGHT, "framesDir", dir.toString()));

            assertTrue(r.isError(), "fov=" + fov + " must be rejected");
            assertTrue(r.getMessage().contains("fov"), r.getMessage());
            assertEquals(0, factory.opens.get(), "the renderer must not open for fov=" + fov);
        }
    }

    @Test
    @Timeout(30)
    void outOfRangePitchIsRejectedBeforeOpeningTheRenderer() {
        for (int pitch : new int[] {-91, 91}) {
            CountingFactory factory = new CountingFactory();
            ExportVideoHandler handler = new ExportVideoHandler(factory);

            Response r = run(handler, params("keyframes", Arrays.asList(
                    params("x", 0, "y", 0, "pitch", pitch), params("x", 40, "y", 0, "pitch", pitch)),
                    "speed", 1, "width", WIDTH, "height", HEIGHT, "framesDir", dir.toString()));

            assertTrue(r.isError(), "pitch=" + pitch + " must be rejected");
            assertTrue(r.getMessage().contains("pitch"), r.getMessage());
            assertEquals(0, factory.opens.get(), "the renderer must not open for pitch=" + pitch);
        }
    }

    @Test
    @Timeout(30)
    void aSingleFramePathIsRejectedBeforeOpeningTheRenderer() {
        CountingFactory identicalFactory = new CountingFactory();
        Response identical = run(new ExportVideoHandler(identicalFactory), params("keyframes",
                Arrays.asList(params("x", 0, "y", 0), params("x", 0, "y", 0)),
                "speed", 1, "width", WIDTH, "height", HEIGHT, "framesDir", dir.toString()));
        assertTrue(identical.isError(), "two identical keyframes render a single frame");
        assertEquals(0, identicalFactory.opens.get(), "the renderer must not open for a single-frame path");

        CountingFactory fastFactory = new CountingFactory();
        Response fast = run(new ExportVideoHandler(fastFactory), params("keyframes", keyframes40cm(),
                "speed", 1e38, "width", WIDTH, "height", HEIGHT, "framesDir", dir.toString()));
        assertTrue(fast.isError(), "a huge speed renders a single frame");
        assertEquals(0, fastFactory.opens.get(), "the renderer must not open for a single-frame path");
    }

    // --- a frames-only export must not need JMF ---

    @Test
    void videoWriterBytecodeHasNoDirectJmfReferences() throws IOException {
        byte[] bytecode;
        try (InputStream in = VideoWriter.class.getResourceAsStream("VideoWriter.class")) {
            assertNotNull(in, "VideoWriter.class must be readable as a resource");
            bytecode = in.readAllBytes();
        }
        for (String constant : constantPoolStrings(bytecode)) {
            for (String jmf : new String[] {"javax/media/protocol/", "javax/media/format/",
                    "javax/media/Buffer", "JPEGImagesToVideo"}) {
                assertFalse(constant.contains(jmf), "VideoWriter must not reference JMF directly: " + constant);
            }
        }
    }

    /** The constant pool's UTF8 entries: class and member references appear here as internal names. */
    private static List<String> constantPoolStrings(byte[] bytecode) throws IOException {
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytecode));
        assertEquals(0xCAFEBABE, in.readInt(), "not a class file");
        in.readUnsignedShort(); // minor version
        in.readUnsignedShort(); // major version
        int count = in.readUnsignedShort();
        List<String> strings = new ArrayList<>();
        for (int i = 1; i < count; i++) {
            int tag = in.readUnsignedByte();
            switch (tag) {
                case 1:
                    strings.add(in.readUTF());
                    break;
                case 7: case 8: case 16: case 19: case 20:
                    in.skipBytes(2);
                    break;
                case 15:
                    in.skipBytes(3);
                    break;
                case 3: case 4:
                    in.skipBytes(4);
                    break;
                case 5: case 6:
                    in.skipBytes(8);
                    i++; // longs and doubles take two slots
                    break;
                case 9: case 10: case 11: case 12: case 17: case 18:
                    in.skipBytes(4);
                    break;
                default:
                    throw new IOException("unknown constant pool tag " + tag + " at entry " + i);
            }
        }
        return strings;
    }

    /** Loads VideoWriter itself, but refuses every JMF class a frames-only export must not need. */
    private static final class JmfBlockingLoader extends ClassLoader {
        JmfBlockingLoader(ClassLoader parent) {
            super(parent);
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (name.equals("javax.media.Buffer") || name.equals("javax.media.Format")
                    || name.startsWith("javax.media.protocol.") || name.startsWith("javax.media.format.")
                    || name.equals("com.eteks.sweethome3d.swing.JPEGImagesToVideo")) {
                throw new ClassNotFoundException("JMF is not on the classpath: " + name);
            }
            if (name.equals("com.sh3d.mcp.command.util.VideoWriter")
                    || name.startsWith("com.sh3d.mcp.command.util.VideoWriter$")) {
                Class<?> loaded = findLoadedClass(name);
                if (loaded == null) {
                    String resource = name.replace('.', '/') + ".class";
                    try (InputStream in = getParent().getResourceAsStream(resource)) {
                        if (in == null) {
                            throw new ClassNotFoundException(name);
                        }
                        byte[] bytes = in.readAllBytes();
                        loaded = defineClass(name, bytes, 0, bytes.length);
                    } catch (IOException e) {
                        throw new ClassNotFoundException(name, e);
                    }
                }
                if (resolve) {
                    resolveClass(loaded);
                }
                return loaded;
            }
            return super.loadClass(name, resolve);
        }
    }

    /** The throwable an action raises, or null when it completes. */
    private static Throwable failureOf(Executable action) {
        try {
            action.execute();
            return null;
        } catch (Throwable t) {
            return t;
        }
    }

    /** Calls VideoWriter.encode under {@code loader}, with a solid renderer and the 11-frame path. */
    private static void invokeEncode(ClassLoader loader, Path movie, Path frames) throws Exception {
        Class<?> writer = loader.loadClass("com.sh3d.mcp.command.util.VideoWriter");
        Class<?> rendererType = loader.loadClass("com.sh3d.mcp.command.util.VideoWriter$FrameRenderer");
        BufferedImage image = new BufferedImage(WIDTH, HEIGHT, BufferedImage.TYPE_INT_RGB);
        Object renderer = Proxy.newProxyInstance(loader, new Class<?>[] {rendererType}, (proxy, method, args) -> {
            switch (method.getName()) {
                case "render": return image;
                case "close": return null;
                case "toString": return "solid test renderer";
                case "hashCode": return System.identityHashCode(proxy);
                case "equals": return proxy == args[0];
                default: throw new UnsupportedOperationException(method.getName());
            }
        });
        Method encode = writer.getMethod("encode", List.class, rendererType,
                int.class, int.class, int.class, Path.class, Path.class);
        try {
            encode.invoke(null, elevenFrames(), renderer, WIDTH, HEIGHT, 25, movie, frames);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception) {
                throw (Exception) cause;
            }
            if (cause instanceof Error) {
                throw (Error) cause;
            }
            throw e;
        }
    }

    @Test
    @Timeout(30)
    void framesOnlyExportRunsWithoutJmfClasses() throws Exception {
        Path frames = dir.resolve("frames");
        JmfBlockingLoader loader = new JmfBlockingLoader(VideoWriter.class.getClassLoader());

        Throwable failure = failureOf(() -> invokeEncode(loader, null, frames));

        assertNull(failure, "a frames-only export must not need JMF: " + failure);
        for (int i = 1; i <= 11; i++) {
            assertNotNull(ImageIO.read(framePath(frames, i).toFile()), "frame " + i + " must be a readable JPEG");
        }
    }

    @Test
    @Timeout(30)
    void movieExportWithoutJmfFailsWithAClearIOException() throws Exception {
        Path movie = dir.resolve("tour.mov");
        JmfBlockingLoader loader = new JmfBlockingLoader(VideoWriter.class.getClassLoader());

        Throwable failure = failureOf(() -> invokeEncode(loader, movie, null));

        assertNotNull(failure, "a movie export without JMF must fail");
        assertTrue(failure instanceof IOException, "expected a clear IOException, got: " + failure);
        String message = String.valueOf(failure.getMessage()).toLowerCase(Locale.ROOT);
        assertTrue(message.contains("jmf") || message.contains("framesdir"),
                "the error must point at JMF or framesDir: " + failure.getMessage());
    }

    // --- the Windows setup script must parse under cmd.exe ---

    @Test
    void windowsSetupScriptEscapesProgramFilesX86InsideForBlocks() throws IOException {
        Path script = Paths.get("scripts", "setup-dev.bat");
        assertTrue(Files.isRegularFile(script), "expected " + script.toAbsolutePath());
        // Inside a parenthesized for block the ')' of %ProgramFiles(x86)% closes the block early unless escaped
        Pattern programFilesX86 = Pattern.compile("%ProgramFiles(\\^?)\\(x86(\\^?)\\)%");
        List<String> violations = new ArrayList<>();
        boolean inForBlock = false;
        int depth = 0;
        List<String> lines = Files.readAllLines(script, StandardCharsets.UTF_8);
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            if (!inForBlock && depth == 0 && line.trim().toLowerCase(Locale.ROOT).startsWith("for ")) {
                inForBlock = true;
            }
            if (inForBlock) {
                Matcher matcher = programFilesX86.matcher(line);
                while (matcher.find()) {
                    if (!"^".equals(matcher.group(1)) || !"^".equals(matcher.group(2))) {
                        violations.add("line " + (i + 1) + ": " + line.trim());
                    }
                }
            }
            for (int c = 0; c < line.length(); c++) {
                char ch = line.charAt(c);
                if (ch == '^') {
                    c++; // an escaped character is literal, not a block delimiter
                } else if (ch == '(') {
                    depth++;
                } else if (ch == ')') {
                    depth--;
                }
            }
            if (inForBlock && depth == 0) {
                inForBlock = false;
            }
        }
        assertTrue(violations.isEmpty(),
                "unescaped %ProgramFiles(x86)% inside for blocks breaks cmd.exe parsing:\n"
                        + String.join("\n", violations));
    }

    // --- lifecycle and publication contracts of an in-flight export ---

    /** Incompressible frames so the QuickTime muxer spends real time finalizing the movie. */
    private static VideoWriter.FrameRenderer noisyFrames(int width, int height, long seed) {
        Random random = new Random(seed);
        return camera -> {
            BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
            for (int y = 0; y < height; y++) {
                for (int x = 0; x < width; x++) {
                    image.setRGB(x, y, random.nextInt());
                }
            }
            return image;
        };
    }

    /** A flat white frame of the given square size, cheap to render and to mux. */
    private static VideoWriter.FrameRenderer whiteFrames(int size) {
        BufferedImage image = new BufferedImage(size, size, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, size, size);
        g.dispose();
        return camera -> image;
    }

    @Test
    @Timeout(60)
    void aCancelAcknowledgedAfterTheLastFrameMustNotPublish() throws Exception {
        Path movie = dir.resolve("tour.mov");
        byte[] oldMovie = "OLD-MOVIE-BEFORE-CANCEL".getBytes(StandardCharsets.US_ASCII);
        Files.write(movie, oldMovie);
        Path frames = dir.resolve("frames");
        Files.createDirectories(frames);
        byte[][] oldFrame = new byte[6][];
        for (int i = 1; i <= 5; i++) {
            oldFrame[i] = ("OLD-FRAME-" + i).getBytes(StandardCharsets.US_ASCII);
            Files.write(framePath(frames, i), oldFrame[i]);
        }
        ExportVideoHandler handler = new ExportVideoHandler(
                (home, preferences, width, height, best) -> noisyFrames(width, height, 11));

        Response started = run(handler, params("keyframes", keyframes40cm(), "speed", 1,
                "width", 640, "height", 480, "filePath", movie.toString(),
                "framesDir", frames.toString(), "waitSec", 0));
        assertTrue(started.isOk(), started.getMessage());
        String jobId = (String) started.getData().get("jobId");
        int frameCount = ((Number) started.getData().get("frameCount")).intValue();

        // Every frame is rendered, but the muxer is still finalizing and nothing is published yet.
        Response progress = status(handler, "jobId", jobId, "waitSec", 0);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (((Number) progress.getData().get("framesDone")).intValue() < frameCount) {
            assertTrue(System.nanoTime() < deadline, "the render never reached the last frame");
            LockSupport.parkNanos(100_000);
            progress = status(handler, "jobId", jobId, "waitSec", 0);
        }
        Response cancelling = status(handler, "jobId", jobId, "cancel", true, "waitSec", 0);
        assertEquals("cancelling", cancelling.getData().get("state"),
                "a cancel arriving during finalization must be acknowledged as 'cancelling'");

        Response finished = status(handler, "jobId", jobId, "waitSec", 30);
        assertEquals("cancelled", finished.getData().get("state"),
                "a cancel acknowledged as 'cancelling' must end 'cancelled', never 'done'");
        assertArrayEquals(oldMovie, Files.readAllBytes(movie), "the previous movie must survive the cancel");
        for (int i = 1; i <= 5; i++) {
            assertArrayEquals(oldFrame[i], Files.readAllBytes(framePath(frames, i)),
                    "previous frame " + i + " must survive the cancel");
        }
    }

    @Test
    @Timeout(60)
    void doneIsNotReportedBeforeRendererCloseFinishes() throws Exception {
        Path frames = dir.resolve("frames");
        CountDownLatch closeEntered = new CountDownLatch(1);
        CountDownLatch allowClose = new CountDownLatch(1);
        AtomicBoolean closeFinished = new AtomicBoolean();
        ExportVideoHandler handler = new ExportVideoHandler((home, preferences, width, height, best) ->
                new VideoWriter.FrameRenderer() {
                    final VideoWriter.FrameRenderer solid = solidFrames();

                    @Override
                    public BufferedImage render(Camera camera) throws IOException {
                        return solid.render(camera);
                    }

                    @Override
                    public void close() {
                        closeEntered.countDown();
                        try {
                            if (!allowClose.await(5, TimeUnit.SECONDS)) {
                                throw new IllegalStateException("the test never allowed close() to finish");
                            }
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException("interrupted inside close()", e);
                        }
                        closeFinished.set(true);
                    }
                });

        Response started = run(handler, params("keyframes", keyframes40cm(), "speed", 1,
                "width", WIDTH, "height", HEIGHT, "framesDir", frames.toString(), "waitSec", 0));
        assertTrue(started.isOk(), started.getMessage());
        String jobId = (String) started.getData().get("jobId");
        assertTrue(closeEntered.await(10, TimeUnit.SECONDS), "renderer.close() must be reached");

        Response whileClosing = status(handler, "jobId", jobId, "waitSec", 0);
        assertEquals("rendering", whileClosing.getData().get("state"),
                "the job must stay 'rendering' until renderer.close() has finished");
        assertFalse(closeFinished.get(), "close() must still be in progress");

        allowClose.countDown();
        Response done = status(handler, "jobId", jobId, "waitSec", 10);
        assertTrue(done.isOk(), done.getMessage());
        assertEquals("done", done.getData().get("state"));
        assertTrue(closeFinished.get(), "renderer.close() must finish before 'done' is reported");
    }

    @Test
    @Timeout(60)
    void aRenderFailureIsNotMaskedByACancelRequest() throws Exception {
        Path movie = dir.resolve("tour.mov");
        CountDownLatch errorFrameReached = new CountDownLatch(1);
        CountDownLatch cancelIssued = new CountDownLatch(1);
        ExportVideoHandler handler = new ExportVideoHandler((home, preferences, width, height, best) ->
                new VideoWriter.FrameRenderer() {
                    final VideoWriter.FrameRenderer noisy = noisyFrames(width, height, 3);
                    final AtomicInteger renders = new AtomicInteger();

                    @Override
                    public BufferedImage render(Camera camera) throws IOException {
                        if (renders.incrementAndGet() == 9) {
                            errorFrameReached.countDown();
                            try {
                                if (!cancelIssued.await(10, TimeUnit.SECONDS)) {
                                    throw new IOException("the test never issued the cancel");
                                }
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                throw new IOException("interrupted at the failing frame", e);
                            }
                            throw new OutOfMemoryError("simulated OOM");
                        }
                        return noisy.render(camera);
                    }
                });

        Response started = run(handler, params("keyframes", keyframes40cm(), "speed", 1,
                "width", 640, "height", 480, "filePath", movie.toString(), "waitSec", 0));
        assertTrue(started.isOk(), started.getMessage());
        String jobId = (String) started.getData().get("jobId");
        assertTrue(errorFrameReached.await(20, TimeUnit.SECONDS), "the render must reach the failing frame");

        Response cancelling = status(handler, "jobId", jobId, "cancel", true, "waitSec", 0);
        assertEquals("cancelling", cancelling.getData().get("state"));
        cancelIssued.countDown();

        Response finished = status(handler, "jobId", jobId, "waitSec", 30);
        assertTrue(finished.isError(),
                "a genuine render failure must surface as an error, not 'cancelled': " + finished.getData());
        String message = String.valueOf(finished.getMessage());
        assertTrue(message.contains("simulated OOM") || message.contains("out of memory")
                        || message.contains("Frame rendering failed"),
                "the error must name the failure cause: " + message);
    }

    @Test
    @Timeout(90)
    void aFailedCombinedPublishLeavesBothOutputsIntact() throws Exception {
        Path movie = dir.resolve("tour.mov");
        byte[] oldMovie = "OLD-MOVIE".getBytes(StandardCharsets.US_ASCII);
        Files.write(movie, oldMovie);
        Path frames = dir.resolve("frames");
        Files.createDirectories(frames);
        int frameCount = 500;
        int victim = 499;
        byte[][] oldFrame = new byte[frameCount + 1][];
        for (int i = 1; i <= frameCount; i++) {
            oldFrame[i] = ("OLD-" + i).getBytes(StandardCharsets.US_ASCII);
            Files.write(framePath(frames, i), oldFrame[i]);
        }
        List<Camera> path = new ArrayList<>();
        for (int i = 0; i < frameCount; i++) {
            path.add(new Camera(i, 0, 170, 0, 0, 1));
        }

        // The movie is published before the frames; the instant it changes, a late frame target becomes a
        // directory so the frames publish fails partway through, after the movie was already replaced.
        CountDownLatch sabotaged = new CountDownLatch(1);
        AtomicReference<Throwable> observerError = new AtomicReference<>();
        Thread observer = new Thread(() -> {
            try {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
                while (System.nanoTime() < deadline) {
                    if (Files.size(movie) != oldMovie.length) {
                        Path target = framePath(frames, victim);
                        Files.deleteIfExists(target);
                        Files.createDirectory(target);
                        Files.write(target.resolve("blocker.txt"), new byte[] {1});
                        sabotaged.countDown();
                        return;
                    }
                    LockSupport.parkNanos(50_000);
                }
            } catch (Throwable t) {
                observerError.set(t);
            }
        }, "publish-observer");
        observer.setDaemon(true);
        observer.start();

        Throwable failure = failureOf(() ->
                VideoWriter.encode(path, whiteFrames(16), 16, 16, 25, movie, frames));
        observer.join(10_000);
        assertNull(observerError.get(), "the observer must not fail: " + observerError.get());
        assertTrue(sabotaged.await(1, TimeUnit.SECONDS),
                "the observer must sabotage a frame target after the movie was published");
        assertNotNull(failure, "publishing must fail when a frame target became a directory");
        assertTrue(failure instanceof IOException, "expected an IOException, got: " + failure);

        assertArrayEquals(oldMovie, Files.readAllBytes(movie),
                "a failed frames publish must leave the previous movie untouched");
        for (int i = 1; i <= frameCount; i++) {
            if (i == victim) {
                continue; // the injected fault, not user data
            }
            assertArrayEquals(oldFrame[i], Files.readAllBytes(framePath(frames, i)),
                    "a failed publish must leave previous frame " + i + " untouched");
        }
    }

    @Test
    @Timeout(60)
    void aCancelDuringStartupMustNotStartTheRender() throws Exception {
        Path movie = dir.resolve("tour.mov");
        byte[] oldMovie = "OLD-MOVIE-BEFORE-DESTROY".getBytes(StandardCharsets.US_ASCII);
        Files.write(movie, oldMovie);
        Path frames = oldFrames();
        CountDownLatch insideEdt = new CountDownLatch(1);
        CountDownLatch releaseEdt = new CountDownLatch(1);
        HomeAccessor blocking = new HomeAccessor(new Home(), null) {
            @Override
            public <T> T runOnEDT(Callable<T> task) {
                insideEdt.countDown();
                try {
                    if (!releaseEdt.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("the test never released the EDT gate");
                    }
                    return task.call();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("interrupted at the EDT gate", e);
                } catch (Exception e) {
                    throw new IllegalStateException("the EDT task failed", e);
                }
            }
        };
        ExportVideoHandler handler = new ExportVideoHandler(
                (home, preferences, width, height, best) -> solidFrames());
        AtomicReference<Response> result = new AtomicReference<>();
        AtomicReference<Throwable> error = new AtomicReference<>();
        Thread caller = new Thread(() -> {
            try {
                result.set(handler.execute(new Request("export_video", params("keyframes", keyframes40cm(),
                        "speed", 1, "width", WIDTH, "height", HEIGHT, "filePath", movie.toString(),
                        "framesDir", frames.toString(), "waitSec", 10)), blocking));
            } catch (Throwable t) {
                error.set(t);
            }
        }, "export-caller");
        caller.start();
        assertTrue(insideEdt.await(10, TimeUnit.SECONDS), "execute must reach the EDT snapshot");

        handler.cancelActiveJob(); // stands in for the plugin being destroyed mid-request
        releaseEdt.countDown();
        caller.join(20_000);

        assertNull(error.get(), "execute must not throw: " + error.get());
        Response r = result.get();
        assertNotNull(r, "execute must return a response");
        assertTrue(r.isError() || "cancelled".equals(r.getData().get("state")),
                "an export cancelled during startup must not complete: " + r.getStatus() + " " + r.getData());
        assertArrayEquals(oldMovie, Files.readAllBytes(movie), "the previous movie must survive");
        assertOldFramesUntouched(frames);
    }

    // --- regressions: staging integrity, rendering-error isolation, EDT snapshot, strict numeric params ---

    @Test
    @Timeout(30)
    void anEmptyStagingMovieMustNotOverwriteTheExistingMovie() throws IOException {
        Path movie = existingMovie();
        AtomicBoolean emptied = new AtomicBoolean();
        // Stand-in for a muxer that wrote elsewhere (e.g. a UNC path) and left the staging file empty
        VideoWriter.BeforePublish emptyTheStagingMovie = () -> {
            try (DirectoryStream<Path> entries = Files.newDirectoryStream(dir, ".sh3d-video-*.mov")) {
                for (Path staging : entries) {
                    Files.write(staging, new byte[0]);
                    emptied.set(true);
                }
            }
        };

        assertThrows(IOException.class, () ->
                VideoWriter.encode(elevenFrames(), solidFrames(), WIDTH, HEIGHT, 25, movie, null,
                        emptyTheStagingMovie));

        assertTrue(emptied.get(), "the test must have found and emptied the staged movie");
        assertMovieUntouched(movie);
        assertNoLeftovers(dir);
    }

    @Test
    void reusedCanvasInstallsATemporaryRenderingErrorObserver() throws IOException {
        byte[] bytecode;
        try (InputStream in = VideoWriter.class.getResourceAsStream("VideoWriter$ReusedCanvas.class")) {
            assertNotNull(in, "VideoWriter$ReusedCanvas.class must be readable as a resource");
            bytecode = in.readAllBytes();
        }
        List<String> constants = constantPoolStrings(bytecode);
        assertTrue(constants.stream().anyMatch(s -> s.contains("Component3DManager")),
                "ReusedCanvas must render through Component3DManager");
        assertTrue(constants.stream().anyMatch(s -> s.contains("setRenderingErrorObserver")),
                "ReusedCanvas must install a temporary RenderingErrorObserver while it renders, so a rendering "
                        + "error fails the export instead of reaching the application's global exit handler");
    }

    @Test
    @Timeout(30)
    void theSavedVideoPathIsSnapshottedOnTheEdt() {
        AtomicBoolean onEdt = new AtomicBoolean();
        List<String> violations = Collections.synchronizedList(new ArrayList<>());
        Camera first = new EdtCamera(0, 0, 170, 0, 0, (float) Math.toRadians(63), onEdt, violations);
        Camera second = new EdtCamera(100, 0, 170, 0, 0, (float) Math.toRadians(63), onEdt, violations);
        Home home = new Home();
        home.getEnvironment().setVideoCameraPath(Arrays.asList(first, second));
        HomeAccessor accessor = new HomeAccessor(home, null) {
            @Override
            public <T> T runOnEDT(Callable<T> task) {
                onEdt.set(true);
                try {
                    return task.call();
                } catch (Exception e) {
                    throw new IllegalStateException("the EDT snapshot failed", e);
                } finally {
                    onEdt.set(false);
                    // A user edit landing right after the snapshot must not leak into the export
                    second.setX(40000);
                }
            }
        };
        ExportVideoHandler handler = new ExportVideoHandler(new CountingFactory());

        Response r = handler.execute(new Request("export_video", params("speed", 1,
                "width", WIDTH, "height", HEIGHT, "framesDir", dir.toString())), accessor);

        assertTrue(r.isOk(), "the export must render the EDT snapshot, not the edited live path: " + r.getMessage());
        assertEquals("done", r.getData().get("state"));
        assertEquals(26, ((Number) r.getData().get("frameCount")).intValue(),
                "the snapshot is the original 100 cm path (26 frames), not the edited 40000 cm one");
        assertTrue(violations.isEmpty(), "the stored cameras must not be read outside the EDT: " + violations);
    }

    /** A stored camera that records any read made outside the simulated EDT; clones are plain cameras. */
    private static final class EdtCamera extends Camera {
        private final AtomicBoolean onEdt;
        private final List<String> violations;

        EdtCamera(float x, float y, float z, float yaw, float pitch, float fov,
                  AtomicBoolean onEdt, List<String> violations) {
            super(x, y, z, yaw, pitch, fov);
            this.onEdt = onEdt;
            this.violations = violations;
        }

        private void requireEdt(String what) {
            if (!onEdt.get()) {
                violations.add(what + " on a stored camera outside the EDT");
            }
        }

        @Override public float getX() { requireEdt("getX"); return super.getX(); }
        @Override public float getY() { requireEdt("getY"); return super.getY(); }
        @Override public float getZ() { requireEdt("getZ"); return super.getZ(); }
        @Override public float getYaw() { requireEdt("getYaw"); return super.getYaw(); }
        @Override public float getPitch() { requireEdt("getPitch"); return super.getPitch(); }
        @Override public float getFieldOfView() { requireEdt("getFieldOfView"); return super.getFieldOfView(); }
        @Override public long getTime() { requireEdt("getTime"); return super.getTime(); }

        @Override
        public Camera clone() {
            requireEdt("clone");
            Camera copy = new Camera(super.getX(), super.getY(), super.getZ(),
                    super.getYaw(), super.getPitch(), super.getFieldOfView(), super.getTime(), super.getLens());
            copy.setName(getName());
            return copy;
        }
    }

    @Test
    @Timeout(30)
    void fractionalWidthHeightAndFpsAreRejectedBeforeOpeningTheRenderer() {
        for (Map<String, Object> override : Arrays.asList(
                params("width", 1920.75),
                params("height", 16.5),
                params("fps", 60.5),
                params("width", 100.5))) {
            CountingFactory factory = new CountingFactory();
            ExportVideoHandler handler = new ExportVideoHandler(factory);
            Map<String, Object> request = params("keyframes", keyframes40cm(), "speed", 1,
                    "width", WIDTH, "height", HEIGHT, "framesDir", dir.toString());
            request.putAll(override);

            Response r = run(handler, request);

            assertTrue(r.isError(), "a fractional value must be rejected, not truncated: " + override);
            assertEquals(0, factory.opens.get(), "the renderer must not open for " + override);
        }
    }

    @Test
    @Timeout(120)
    void rendererIsNotClosedWhileARenderIsStillInFlight() throws Exception {
        Assumptions.assumeTrue(System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("linux"),
                "the file-size limit probe needs Linux");
        Path temporary = Files.createDirectory(dir.resolve("child-tmp"));
        Path output = dir.resolve("child.log");
        Path movie = dir.resolve("tour.mov");
        String java = Paths.get(System.getProperty("java.home"), "bin", "java").toString();
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        // A file-size limit makes the QuickTime write fail while a frame is still rendering on the JMF thread.
        Process child = new ProcessBuilder("bash", "-c", "ulimit -c 0; ulimit -f 520; exec \"$@\"",
                "use-after-close-probe", java, "-Xmx256m", "-Djava.io.tmpdir=" + temporary,
                "-cp", classpath, UseAfterCloseProbe.class.getName(), movie.toString())
                .redirectErrorStream(true).redirectOutput(output.toFile()).start();
        String log;
        try {
            assertTrue(child.waitFor(90, TimeUnit.SECONDS), "the probe did not finish: " + Files.readString(output));
            log = Files.readString(output);
        } finally {
            child.destroyForcibly();
            child.waitFor();
        }
        assertTrue(log.contains("frame4Reached=true"), "the probe must reach the gated frame: " + log);
        assertTrue(log.contains("closeCalled=true"), "the write failure must end the export: " + log);
        assertFalse(log.contains("closeWhileRendering=true"),
                "renderer.close() must not run while render() is still in flight: " + log);
    }

    /**
     * Child JVM for {@link #rendererIsNotClosedWhileARenderIsStillInFlight}: renders noisy frames, blocks the
     * fourth inside render(), and reports whether close() ran while that render was still in flight.
     */
    public static class UseAfterCloseProbe {
        public static void main(String[] args) throws Exception {
            Path movie = Paths.get(args[0]);
            int width = 640;
            int height = 480;
            AtomicBoolean renderInProgress = new AtomicBoolean();
            AtomicBoolean closeWhileRendering = new AtomicBoolean();
            CountDownLatch frame4Reached = new CountDownLatch(1);
            CountDownLatch releaseRender = new CountDownLatch(1);
            CountDownLatch closeCalled = new CountDownLatch(1);
            Random random = new Random(7);
            AtomicInteger renders = new AtomicInteger();
            VideoWriter.FrameRenderer renderer = new VideoWriter.FrameRenderer() {
                @Override
                public BufferedImage render(Camera camera) throws IOException {
                    if (renders.incrementAndGet() == 4) {
                        renderInProgress.set(true);
                        frame4Reached.countDown();
                        try {
                            releaseRender.await(20, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        renderInProgress.set(false);
                    }
                    BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
                    for (int y = 0; y < height; y++) {
                        for (int x = 0; x < width; x++) {
                            image.setRGB(x, y, random.nextInt());
                        }
                    }
                    return image;
                }

                @Override
                public void close() {
                    if (renderInProgress.get()) {
                        closeWhileRendering.set(true);
                    }
                    closeCalled.countDown();
                }
            };
            ExportVideoHandler handler = new ExportVideoHandler((home, preferences, w, h, best) -> renderer);
            Map<String, Object> reqParams = params("keyframes", keyframes40cm(), "speed", 1,
                    "width", width, "height", height, "filePath", movie.toString(), "waitSec", 0);
            AtomicReference<Response> response = new AtomicReference<>();
            Thread caller = new Thread(() -> response.set(handler.execute(
                    new Request("export_video", reqParams), new HomeAccessor(new Home(), null))));
            caller.setDaemon(true);
            caller.start();

            boolean reached = frame4Reached.await(30, TimeUnit.SECONDS);
            boolean closed = closeCalled.await(20, TimeUnit.SECONDS);
            releaseRender.countDown();
            caller.join(15_000);

            System.out.println("frame4Reached=" + reached);
            System.out.println("closeCalled=" + closed);
            System.out.println("closeWhileRendering=" + closeWhileRendering.get());
            Response r = response.get();
            System.out.println("response=" + (r == null ? "null" : r.getStatus() + " " + r.getData() + " " + r.getMessage()));
            System.out.flush();
            System.exit(0);
        }
    }
}
