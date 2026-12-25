package com.sh3d.mcp.command.util;

import com.eteks.sweethome3d.j3d.Component3DManager;
import com.eteks.sweethome3d.model.Camera;
import com.eteks.sweethome3d.model.Home;
import com.eteks.sweethome3d.model.UserPreferences;
import com.eteks.sweethome3d.swing.HomeComponent3D;

import com.sun.j3d.utils.universe.SimpleUniverse;

import javax.imageio.ImageIO;
import javax.media.j3d.Canvas3D;
import javax.media.j3d.IllegalRenderingStateException;
import javax.media.j3d.View;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Renders frames and writes them as a QuickTime Motion JPEG movie (through Sweet Home 3D's QuickTime
 * writer, as its Create video dialog does) and/or a {@code frame_%05d.jpg} sequence.
 *
 * <p>Outputs are staged into temporary siblings/subdirectories and published only after rendering and
 * muxing complete without errors, so existing user movies and frame sequences survive failures and cancels.
 */
public final class VideoWriter {

    private static final Logger LOG = Logger.getLogger(VideoWriter.class.getName());
    private static final String TEMP_MOVIE_PREFIX = ".sh3d-video-";
    private static final String TEMP_FRAMES_PREFIX = ".sh3d-frames-";
    private static final String TEMP_BACKUP_PREFIX = ".sh3d-backup-";
    private static final Set<String> QUICKTIME_TOP_LEVEL_ATOMS = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList("moov", "mdat", "ftyp", "wide", "free", "skip", "pnot")));
    private static final String JMF_UNAVAILABLE_MESSAGE =
            "QuickTime (.mov) export requires JMF, which is unavailable in this Sweet Home 3D runtime; "
                    + "use 'framesDir' instead";

    private VideoWriter() {
    }

    /** Renders a camera to an image of the video size. */
    public interface FrameRenderer {
        BufferedImage render(Camera camera) throws IOException;

        default void close() {
        }
    }

    /** Hook run after staging finishes and before any user target is mutated. */
    @FunctionalInterface
    public interface BeforePublish {
        void run() throws IOException;
    }

    /**
     * Checks that a movie target is not a symbolic link, directory, or special file.
     *
     * @throws IOException if the target exists and is not a regular file
     */
    public static void validateMovieTarget(Path movie) throws IOException {
        if (Files.isSymbolicLink(movie)
                || Files.isDirectory(movie, LinkOption.NOFOLLOW_LINKS)
                || (Files.exists(movie, LinkOption.NOFOLLOW_LINKS)
                && !Files.isRegularFile(movie, LinkOption.NOFOLLOW_LINKS))) {
            throw new IOException("Movie target must be a regular file, not a directory or symbolic link: " + movie);
        }
    }

    /**
     * Checks that a frames directory target is not a symbolic link or non-directory file.
     *
     * @throws IOException if the target is a symbolic link or exists as a non-directory
     */
    public static void validateFramesDirTarget(Path dir) throws IOException {
        if (Files.isSymbolicLink(dir)
                || (Files.exists(dir, LinkOption.NOFOLLOW_LINKS)
                && !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS))) {
            throw new IOException("framesDir must be a directory, not a file or symbolic link: " + dir);
        }
    }

    /** Renders every frame once, writing its JPEG to {@code dir} and/or muxing it into {@code movie}. */
    public static void encode(List<Camera> frames, FrameRenderer renderer, int width, int height, int fps,
                              Path movie, Path dir) throws IOException {
        encode(frames, renderer, width, height, fps, movie, dir, null);
    }

    /**
     * Renders every frame once into staging outputs, calls {@code beforePublish} (if non-null) right before
     * mutating user targets, and publishes {@code movie} and/or {@code dir} transactionally with rollback on error.
     */
    public static void encode(List<Camera> frames, FrameRenderer renderer, int width, int height, int fps,
                              Path movie, Path dir, BeforePublish beforePublish) throws IOException {
        if (movie != null) {
            validateMovieTarget(movie);
            ensureJmfAvailable();
        }
        if (dir != null) {
            validateFramesDirTarget(dir);
        }

        Path movieParent = null;
        if (movie != null) {
            movieParent = movie.toAbsolutePath().normalize().getParent();
            if (movieParent != null) {
                Files.createDirectories(movieParent);
                checkUsableSpace(movieParent, frames.size(), width, height);
            }
        }
        if (dir != null) {
            Files.createDirectories(dir);
            checkUsableSpace(dir, frames.size(), width, height);
        }

        Path stagingDir = null;
        Path tempMovie = null;
        Path localMux = null;
        try {
            if (dir != null) {
                stagingDir = Files.createTempDirectory(dir, TEMP_FRAMES_PREFIX);
            }
            boolean uncMovie = false;
            if (movie != null) {
                uncMovie = isUncPath(movie);
                tempMovie = movieParent != null
                        ? Files.createTempFile(movieParent, TEMP_MOVIE_PREFIX, ".mov")
                        : Files.createTempFile(TEMP_MOVIE_PREFIX, ".mov");
                if (uncMovie) {
                    localMux = Files.createTempFile(TEMP_MOVIE_PREFIX, ".mov");
                }
            }

            JpegFrames jpegs = new JpegFrames(frames, renderer, stagingDir);
            if (movie == null) {
                while (jpegs.hasNext()) {
                    jpegs.next();
                }
            } else {
                // Render the first frame before JMF starts: its QuickTime muxer hangs on a stream with no frame
                byte[] first = jpegs.next();
                Path muxTarget = uncMovie ? localMux : tempMovie;
                try {
                    QuickTimeMovieWriter.write(jpegs, first, width, height, fps, muxTarget);
                } catch (LinkageError e) {
                    throw new IOException(JMF_UNAVAILABLE_MESSAGE, e);
                }
                if (jpegs.hasNext()) {
                    throw new IOException("QuickTime muxer stopped before all frames were encoded");
                }
                if (uncMovie) {
                    verifyMuxedMovie(localMux);
                    Files.copy(localMux, tempMovie, StandardCopyOption.REPLACE_EXISTING);
                }
            }

            if (beforePublish != null) {
                beforePublish.run();
            }

            // Re-validate staged movie and targets right before publishing so neither output is partially updated
            if (movie != null) {
                verifyMuxedMovie(tempMovie);
                validateMovieTarget(movie);
            }
            if (dir != null) {
                validateFramesDirTarget(dir);
                verifyFrameTargetsNotDirectories(dir, frames.size());
            }

            publishOutputs(tempMovie, movie, movieParent, stagingDir, dir, frames.size());
        } finally {
            cleanupTempMovie(localMux);
            cleanupTempMovie(tempMovie);
            deleteTreeQuietly(stagingDir);
        }
    }

    private static boolean isUncPath(Path movie) {
        return movie.toString().startsWith("\\\\")
                || movie.toAbsolutePath().normalize().toString().startsWith("\\\\");
    }

    private static void verifyMuxedMovie(Path candidate) throws IOException {
        if (candidate == null || !Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("QuickTime movie output is empty or incomplete: " + candidate);
        }
        long fileSize = Files.size(candidate);
        if (fileSize < 8) {
            throw new IOException("QuickTime movie output is empty or incomplete: " + candidate);
        }
        byte[] header = new byte[8];
        int totalRead = 0;
        try (InputStream in = Files.newInputStream(candidate)) {
            while (totalRead < header.length) {
                int read = in.read(header, totalRead, header.length - totalRead);
                if (read < 0) {
                    break;
                }
                totalRead += read;
            }
        }
        if (totalRead < header.length) {
            throw new IOException("QuickTime movie output is empty or incomplete: " + candidate);
        }
        long atomSize = ((header[0] & 0xFFL) << 24)
                | ((header[1] & 0xFFL) << 16)
                | ((header[2] & 0xFFL) << 8)
                | (header[3] & 0xFFL);
        String atomType = new String(header, 4, 4, StandardCharsets.US_ASCII);
        if ((atomSize != 0 && atomSize < 8) || !QUICKTIME_TOP_LEVEL_ATOMS.contains(atomType)) {
            throw new IOException("QuickTime movie output is empty or incomplete: " + candidate);
        }
    }

    private static void ensureJmfAvailable() throws IOException {
        ClassLoader loader = VideoWriter.class.getClassLoader();
        try {
            Class.forName("javax.media.Buffer", false, loader);
            Class.forName("javax.media.Format", false, loader);
            Class.forName("javax.media.format.VideoFormat", false, loader);
            Class.forName("javax.media.protocol.PullBufferDataSource", false, loader);
        } catch (ClassNotFoundException | LinkageError e) {
            throw new IOException(JMF_UNAVAILABLE_MESSAGE, e);
        }
    }

    private static void checkUsableSpace(Path targetDir, int frameCount, int width, int height) throws IOException {
        if (frameCount <= 0) {
            return;
        }
        long usable;
        try {
            usable = targetDir.toFile().getUsableSpace();
        } catch (Exception e) {
            LOG.log(Level.FINE, "Could not determine usable disk space for " + targetDir, e);
            return;
        }
        if (usable <= 0) {
            // 0 means unknown on some filesystems
            return;
        }
        long estimatedPerFrame = Math.max(512L, ((long) width * (long) height) / 100L);
        long minRequired = estimatedPerFrame * frameCount;
        if (usable < minRequired) {
            throw new IOException("Not enough disk space in " + targetDir
                    + ": estimated minimum " + minRequired + " bytes, available " + usable + " bytes");
        }
    }

    private static void verifyFrameTargetsNotDirectories(Path targetDir, int frameCount) throws IOException {
        for (int i = 1; i <= frameCount; i++) {
            String name = String.format(Locale.ROOT, "frame_%05d.jpg", i);
            Path dst = targetDir.resolve(name);
            if (Files.isDirectory(dst, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Cannot write frame " + name + ": target is a directory: " + dst);
            }
        }
    }

    private static void publishOutputs(Path tempMovie, Path movie, Path movieParent,
                                       Path stagingDir, Path dir, int frameCount) throws IOException {
        if (movie != null && dir == null) {
            moveAtomicallyOrReplace(tempMovie, movie);
            return;
        }
        Path movieBackupDir = null;
        Path backupMovie = null;
        boolean movieExisted = false;
        boolean moviePublished = false;
        Path framesBackupDir = null;
        List<String> backedUpFrames = new ArrayList<>();
        List<String> publishedNewFrames = new ArrayList<>();
        try {
            if (movie != null) {
                movieExisted = Files.exists(movie, LinkOption.NOFOLLOW_LINKS);
                if (movieExisted) {
                    movieBackupDir = movieParent != null
                            ? Files.createTempDirectory(movieParent, TEMP_BACKUP_PREFIX)
                            : Files.createTempDirectory(TEMP_BACKUP_PREFIX);
                    backupMovie = movieBackupDir.resolve(movie.getFileName());
                    backupExistingMovie(movie, backupMovie);
                }
                moveAtomicallyOrReplace(tempMovie, movie);
                moviePublished = true;
            }
            if (dir != null) {
                framesBackupDir = Files.createTempDirectory(dir, TEMP_BACKUP_PREFIX);
                publishFrames(stagingDir, dir, frameCount, framesBackupDir, backedUpFrames, publishedNewFrames);
            }
        } catch (Throwable primary) {
            if (dir != null && framesBackupDir != null) {
                rollbackFrames(dir, framesBackupDir, backedUpFrames, publishedNewFrames, primary);
            }
            if (moviePublished) {
                rollbackMovie(movie, movieExisted, backupMovie, movieBackupDir, primary);
            } else if (movieBackupDir != null) {
                deleteTreeQuietly(movieBackupDir);
            }
            if (primary instanceof IOException) {
                throw (IOException) primary;
            }
            if (primary instanceof RuntimeException) {
                throw (RuntimeException) primary;
            }
            if (primary instanceof Error) {
                throw (Error) primary;
            }
            throw new IOException("Failed to publish video outputs", primary);
        }
        deleteTreeQuietly(framesBackupDir);
        deleteTreeQuietly(movieBackupDir);
    }

    private static void backupExistingMovie(Path movie, Path backupMovie) throws IOException {
        try {
            Files.createLink(backupMovie, movie);
        } catch (UnsupportedOperationException | IOException | SecurityException linkError) {
            Files.copy(movie, backupMovie, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void publishFrames(Path stagingDir, Path targetDir, int frameCount,
                                      Path backupDir, List<String> backedUp, List<String> publishedNew)
            throws IOException {
        for (int i = 1; i <= frameCount; i++) {
            String name = String.format(Locale.ROOT, "frame_%05d.jpg", i);
            Path src = stagingDir.resolve(name);
            Path dst = targetDir.resolve(name);
            if (Files.isDirectory(dst, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Cannot write frame " + name + ": target is a directory: " + dst);
            }
            if (Files.exists(dst, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(dst)) {
                moveAtomicallyOrReplace(dst, backupDir.resolve(name));
                backedUp.add(name);
            }
            moveAtomicallyOrReplace(src, dst);
            publishedNew.add(name);
        }
        // Frames of an earlier, longer export would be picked up by ffmpeg after this one's last frame
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(targetDir, "frame_[0-9][0-9][0-9][0-9][0-9].jpg")) {
            for (Path entry : entries) {
                String name = entry.getFileName().toString();
                int number = parseFrameNumber(name);
                if (number > frameCount
                        && (Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(entry))) {
                    moveAtomicallyOrReplace(entry, backupDir.resolve(name));
                    backedUp.add(name);
                }
            }
        }
    }

    private static void rollbackFrames(Path targetDir, Path backupDir,
                                       List<String> backedUp, List<String> publishedNew, Throwable primary) {
        boolean allRolledBack = true;
        Set<String> backedUpSet = new HashSet<>(backedUp);
        for (int i = publishedNew.size() - 1; i >= 0; i--) {
            String name = publishedNew.get(i);
            if (!backedUpSet.contains(name)) {
                try {
                    Files.deleteIfExists(targetDir.resolve(name));
                } catch (Throwable rollbackError) {
                    allRolledBack = false;
                    LOG.log(Level.WARNING, "Failed to remove newly published frame during rollback: " + name,
                            rollbackError);
                    primary.addSuppressed(rollbackError);
                }
            }
        }
        for (int i = backedUp.size() - 1; i >= 0; i--) {
            String name = backedUp.get(i);
            Path backupFile = backupDir.resolve(name);
            Path targetFile = targetDir.resolve(name);
            try {
                if (Files.exists(backupFile, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(backupFile)) {
                    moveAtomicallyOrReplace(backupFile, targetFile);
                }
            } catch (Throwable rollbackError) {
                allRolledBack = false;
                LOG.log(Level.WARNING, "Failed to restore frame during rollback: " + name, rollbackError);
                primary.addSuppressed(rollbackError);
            }
        }
        if (allRolledBack) {
            deleteEmptyDirQuietly(backupDir);
        }
    }

    private static void rollbackMovie(Path movie, boolean movieExisted, Path backupMovie,
                                      Path movieBackupDir, Throwable primary) {
        boolean restored = true;
        try {
            if (movieExisted) {
                if (backupMovie != null && Files.exists(backupMovie, LinkOption.NOFOLLOW_LINKS)) {
                    moveAtomicallyOrReplace(backupMovie, movie);
                }
            } else {
                Files.deleteIfExists(movie);
            }
        } catch (Throwable rollbackError) {
            restored = false;
            LOG.log(Level.WARNING, "Failed to restore movie during rollback: " + movie, rollbackError);
            primary.addSuppressed(rollbackError);
        }
        if (restored) {
            deleteEmptyDirQuietly(movieBackupDir);
        }
    }

    private static void deleteEmptyDirQuietly(Path dir) {
        if (dir == null) {
            return;
        }
        try {
            Files.deleteIfExists(dir);
        } catch (IOException e) {
            LOG.log(Level.WARNING, "Could not delete backup directory " + dir, e);
        }
    }

    private static int parseFrameNumber(String fileName) {
        if (!fileName.startsWith("frame_") || !fileName.endsWith(".jpg") || fileName.length() <= 10) {
            return -1;
        }
        try {
            return Integer.parseInt(fileName.substring(6, fileName.length() - 4));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static void moveAtomicallyOrReplace(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void cleanupTempMovie(Path tempMovie) {
        if (tempMovie == null) {
            return;
        }
        deleteQuietly(tempMovie);
        Path parent = tempMovie.getParent();
        if (parent == null || !Files.isDirectory(parent)) {
            return;
        }
        String tempName = tempMovie.getFileName().toString();
        String tempBase = tempName.endsWith(".mov")
                ? tempName.substring(0, tempName.length() - 4)
                : tempName;
        deleteQuietly(parent.resolve(tempBase + ".nonstreamable.mov"));
        deleteQuietly(parent.resolve(tempName + ".nonstreamable.mov"));
    }

    private static void deleteTreeQuietly(Path root) {
        if (root == null || !Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try {
            Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    deleteQuietly(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    deleteQuietly(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path dir, IOException exc) {
                    deleteQuietly(dir);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            LOG.log(Level.WARNING, "Failed to clean up staging directory " + root, e);
        }
    }

    private static void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException e) {
            LOG.log(Level.FINE, "Could not delete temporary file " + path, e);
        }
    }

    /** Java 3D offscreen frames, rendered at 2x and averaged down, like VideoPanel.Image3DGenerator. */
    public static final class OffscreenFrames implements FrameRenderer {
        private final Home home;
        private final HomeComponent3D component3D;
        private final BufferedImage image;
        /** One canvas for every frame when SH3D's internals allow it, else null (a new canvas per frame). */
        private final ReusedCanvas canvas;

        /** Call from the thread that renders; {@code home} must be a clone nobody else uses. */
        public OffscreenFrames(Home home, UserPreferences preferences, int width, int height, boolean shadowOnFloor) {
            if (!Component3DManager.getInstance().isOffScreenImageSupported()) {
                throw new IllegalStateException("Offscreen 3D rendering is not available on this system");
            }
            this.home = home;
            this.component3D = new HomeComponent3D(home, preferences, null, shadowOnFloor, null);
            try {
                this.component3D.startOffscreenImagesCreation();
                this.image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
                this.canvas = ReusedCanvas.open(component3D, 2 * width, 2 * height);
            } catch (Throwable t) {
                try {
                    this.component3D.endOffscreenImagesCreation();
                } catch (Throwable suppressed) {
                    t.addSuppressed(suppressed);
                }
                throw t;
            }
        }

        @Override
        public BufferedImage render(Camera camera) throws IOException {
            // Setting the camera (not moving the current one) skips the 3D view's animation interpolator
            home.setCamera(camera);
            BufferedImage big = canvas != null
                    ? canvas.render(camera)
                    : component3D.getOffScreenImage(2 * image.getWidth(), 2 * image.getHeight());
            Graphics2D g = image.createGraphics();
            // Bilinear at exactly 1/2 averages each 2x2 block
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.drawImage(big, 0, 0, image.getWidth(), image.getHeight(), null);
            g.dispose();
            return image;
        }

        @Override
        public void close() {
            try {
                if (canvas != null) {
                    canvas.close();
                }
            } finally {
                component3D.endOffscreenImagesCreation();
            }
        }
    }

    /**
     * One offscreen canvas kept on HomeComponent3D's offscreen view for a whole video.
     *
     * <p>{@code HomeComponent3D.getOffScreenImage} builds a new canvas for every image, and
     * {@code Component3DManager} runs {@code System.gc()} before creating each one: a full collection per
     * frame, which gets slower with every model and texture the home loads, plus a new GL context the scene
     * is prepared for again. Sweet Home 3D has no public way to keep a canvas, so this reaches its offscreen
     * view and camera setup by reflection, and {@link #open} returns null when they are not there.
     */
    static final class ReusedCanvas {
        private final HomeComponent3D component3D;
        private final View view;
        private final Method updateView;
        private final Canvas3D canvas;
        private final int width;
        private final int height;

        private ReusedCanvas(HomeComponent3D component3D, View view, Method updateView, Canvas3D canvas,
                             int width, int height) {
            this.component3D = component3D;
            this.view = view;
            this.updateView = updateView;
            this.canvas = canvas;
            this.width = width;
            this.height = height;
        }

        /** Attaches a canvas to {@code component3D}'s offscreen view, or returns null if that view is out of reach. */
        static ReusedCanvas open(HomeComponent3D component3D, int width, int height) {
            View view = null;
            Canvas3D canvas = null;
            try {
                Field universe = HomeComponent3D.class.getDeclaredField("offscreenUniverse");
                universe.setAccessible(true);
                Method updateView = HomeComponent3D.class.getDeclaredMethod(
                        "updateView", View.class, Camera.class, int.class, int.class);
                updateView.setAccessible(true);
                view = ((SimpleUniverse) universe.get(component3D)).getViewer().getView();
                // Transparent surfaces (water, glass) are depth-sorted against the eye as in Sweet Home 3D's
                // 3D view. A new canvas per frame (SH3D's Create video) sorts against a default eye instead:
                // a camera-independent order, so shades can differ from it where transparent surfaces overlap.
                Component3DManager manager = Component3DManager.getInstance();
                Component3DManager.RenderingErrorObserver previous = manager.getRenderingErrorObserver();
                CountDownLatch errorLatch = new CountDownLatch(1);
                manager.setRenderingErrorObserver(new Component3DManager.RenderingErrorObserver() {
                    @Override
                    public void errorOccured(int errorCode, String errorMessage) {
                        errorLatch.countDown();
                    }
                });
                try {
                    canvas = manager.getOffScreenCanvas3D(width, height);
                    view.addCanvas3D(canvas);
                    if (errorLatch.await(10, TimeUnit.MILLISECONDS)) {
                        throw new IllegalRenderingStateException("Off screen rendering unavailable");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    IllegalRenderingStateException error =
                            new IllegalRenderingStateException("Off screen rendering interrupted");
                    error.initCause(e);
                    throw error;
                } finally {
                    manager.setRenderingErrorObserver(previous);
                }
                return new ReusedCanvas(component3D, view, updateView, canvas, width, height);
            } catch (ReflectiveOperationException | RuntimeException e) {
                cleanupCanvas(view, canvas);
                LOG.log(Level.INFO, "Offscreen canvas can't be reused, rendering one per frame", e);
                return null;
            } catch (Throwable t) {
                cleanupCanvas(view, canvas);
                throw t;
            }
        }

        private static void cleanupCanvas(View view, Canvas3D canvas) {
            if (view != null && canvas != null) {
                try {
                    view.removeCanvas3D(canvas);
                } catch (RuntimeException ignored) {
                    // Best-effort cleanup if the canvas was attached before failure
                }
            }
            if (canvas != null) {
                try {
                    canvas.setOffScreenBuffer(null);
                } catch (RuntimeException ignored) {
                    // Java 3D 1.3 may throw NullPointerException, as Component3DManager notes
                }
            }
        }

        BufferedImage render(Camera camera) throws IOException {
            try {
                updateView.invoke(component3D, view, camera, width, height);
            } catch (ReflectiveOperationException e) {
                throw new IOException("Can't place the 3D view camera: " + e, e);
            }
            Component3DManager manager = Component3DManager.getInstance();
            Component3DManager.RenderingErrorObserver previous = manager.getRenderingErrorObserver();
            CountDownLatch errorLatch = new CountDownLatch(1);
            manager.setRenderingErrorObserver(new Component3DManager.RenderingErrorObserver() {
                @Override
                public void errorOccured(int errorCode, String errorMessage) {
                    errorLatch.countDown();
                }
            });
            try {
                canvas.renderOffScreenBuffer();
                canvas.waitForOffScreenRendering();
                if (errorLatch.await(10, TimeUnit.MILLISECONDS)) {
                    throw new IllegalRenderingStateException("Off screen rendering unavailable");
                }
                return canvas.getOffScreenBuffer().getImage();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                IllegalRenderingStateException error =
                        new IllegalRenderingStateException("Off screen rendering interrupted");
                error.initCause(e);
                throw error;
            } finally {
                manager.setRenderingErrorObserver(previous);
            }
        }

        void close() {
            try {
                view.removeCanvas3D(canvas);
            } finally {
                try {
                    canvas.setOffScreenBuffer(null);
                } catch (RuntimeException e) {
                    // Java 3D 1.3 may throw NullPointerException, as Component3DManager notes
                }
            }
        }
    }

    /** Lazily renders and JPEG-encodes frames, optionally saving each to a directory. */
    static final class JpegFrames {
        private final List<Camera> frames;
        private final FrameRenderer renderer;
        private final Path dir;
        private volatile int index;

        JpegFrames(List<Camera> frames, FrameRenderer renderer, Path dir) {
            this.frames = frames;
            this.renderer = renderer;
            this.dir = dir;
        }

        boolean hasNext() {
            return index < frames.size();
        }

        byte[] next() throws IOException {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ImageIO.write(renderer.render(frames.get(index)), "JPEG", out);
            byte[] jpeg = out.toByteArray();
            int writtenIndex = index + 1;
            index = writtenIndex;
            if (dir != null) {
                Files.write(dir.resolve(String.format(Locale.ROOT, "frame_%05d.jpg", writtenIndex)), jpeg);
            }
            return jpeg;
        }
    }
}
