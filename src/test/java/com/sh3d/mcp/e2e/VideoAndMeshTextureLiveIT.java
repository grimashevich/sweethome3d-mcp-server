package com.sh3d.mcp.e2e;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VideoAndMeshTextureLiveIT extends LiveEditingTestBase {
    private static final Set<String> QUICK_TIME_ATOMS = Set.of("moov", "mdat", "ftyp", "wide", "free", "skip", "pnot");

    @Test
    void generateShapeMeshWithNonPotTextureExportsPreservedImage() throws IOException {
        Path texture = workDir.resolve("non-pot.png");
        BufferedImage source = new BufferedImage(5, 5, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < source.getHeight(); y++) {
            source.setRGB(2, y, 0xFF0000);
        }
        assertTrue(ImageIO.write(source, "png", texture.toFile()));

        String id = str(mcp.call("generate_shape", "mode", "mesh", "name", "Textured mesh",
                "vertices", List.of(
                        List.of(0, 0, 0), List.of(40, 0, 0), List.of(0, 40, 0), List.of(0, 0, 40)),
                "triangles", List.of(
                        List.of(0, 2, 1), List.of(0, 1, 3), List.of(0, 3, 2), List.of(1, 2, 3)),
                "uvs", List.of(
                        List.of(0, 0), List.of(40, 0), List.of(0, 40), List.of(40, 40)),
                "texture", texture.toAbsolutePath().toString(),
                "textureWidth", 50, "textureHeight", 50), "id");
        assertNotNull(byId(objects(state(), "furniture"), id));

        Path archive = workDir.resolve("mesh.zip");
        mcp.call("export_to_obj", "filePath", archive.toString());
        assertTrue(Files.isRegularFile(archive));
        Map<String, byte[]> entries = zipEntries(archive);
        String obj = textEntry(entries, ".obj");
        String mtl = textEntry(entries, ".mtl");
        assertTrue(obj.lines().anyMatch(line -> line.startsWith("vt ")), "OBJ contains texture coordinates");
        assertTrue(mtl.lines().anyMatch(line -> line.startsWith("map_Kd ")), "MTL references a texture image");

        boolean preserved = false;
        for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
            String name = entry.getKey().toLowerCase(Locale.ROOT);
            if (name.endsWith(".png") || name.endsWith(".jpg") || name.endsWith(".jpeg")) {
                BufferedImage exported = ImageIO.read(new ByteArrayInputStream(entry.getValue()));
                assertNotNull(exported, "Invalid exported texture " + entry.getKey());
                if (exported.getWidth() == 5 && exported.getHeight() == 5) {
                    assertEquals(0xFF0000, exported.getRGB(2, 2) & 0xFFFFFF,
                            "The center of the red stripe must survive the export");
                    preserved = true;
                }
            }
        }
        assertTrue(preserved, "ZIP must contain the original 5x5 texture: " + entries.keySet());
    }

    @Test
    void exportVideoCreatesMovAndFramesWithoutChangingScene() throws IOException {
        mcp.call("create_walls", "x", 0, "y", 0, "width", 400, "height", 300, "thickness", 15);
        createRoom(0, 0, "Video room");
        Map<String, Object> before = state();
        Path movie = workDir.resolve("tour.mov");
        Path frames = workDir.resolve("frames");
        List<Object> keyframes = List.of(
                McpLiveClient.args("x", 50, "y", 50, "z", 160,
                        "lookAt", McpLiveClient.args("x", 200, "y", 150, "z", 0)),
                McpLiveClient.args("x", 350, "y", 50, "z", 160,
                        "lookAt", McpLiveClient.args("x", 200, "y", 150, "z", 0)));

        ToolResult started = mcp.callTool("export_video", McpLiveClient.args(
                "keyframes", keyframes, "width", 160, "height", 120, "fps", 10,
                "durationSec", 0.4, "quality", "fast", "filePath", movie.toString(),
                "framesDir", frames.toString(), "waitSec", 30), Duration.ofSeconds(40));
        skipIfRenderingUnavailable(started);
        assertFalse(started.isError(), "export_video failed: " + started);
        Map<String, Object> status = started.json();

        long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        while ("rendering".equals(status.get("state")) && System.nanoTime() < deadline) {
            ToolResult current = mcp.callTool("export_video_status", McpLiveClient.args(
                    "jobId", str(status, "jobId"), "waitSec", 30), Duration.ofSeconds(40));
            skipIfRenderingUnavailable(current);
            assertFalse(current.isError(), "export_video_status failed: " + current);
            status = current.json();
        }

        assertEquals("done", status.get("state"), String.valueOf(status));
        assertTrue(num(status, "frameCount") >= 2, String.valueOf(status));
        assertTrue(Files.isRegularFile(movie), "The MOV file was not created");
        assertTrue(Files.size(movie) >= 8, "The MOV file is too short");
        byte[] bytes = Files.readAllBytes(movie);
        String atom = new String(bytes, 4, 4, StandardCharsets.US_ASCII);
        assertTrue(QUICK_TIME_ATOMS.contains(atom), "Unexpected first QuickTime atom: " + atom);

        BufferedImage firstFrame = ImageIO.read(frames.resolve("frame_00001.jpg").toFile());
        assertNotNull(firstFrame, "The first JPEG frame cannot be decoded");
        assertEquals(160, firstFrame.getWidth());
        assertEquals(120, firstFrame.getHeight());
        assertNoDifferences("Video export must not edit the scene", differences("scene", before, state()));
    }

    @Test
    void exportVideoRejectsOversizedCentimeterKeyframeBeforeRendering() {
        Path movie = workDir.resolve("should-not-exist.mov");
        List<Object> keyframes = List.of(
                McpLiveClient.args("x", 100001, "y", 0, "z", 160, "yaw", 0, "pitch", 0),
                McpLiveClient.args("x", 100, "y", 0, "z", 160, "yaw", 0, "pitch", 0));

        ToolResult result = mcp.callTool("export_video", McpLiveClient.args(
                "keyframes", keyframes, "filePath", movie.toString()));

        assertTrue(result.isError(), "Expected a centimeter limit error: " + result);
        assertTrue(result.text().contains("100000"), result.text());
        assertFalse(Files.exists(movie), "A rejected export must not create a MOV file");
    }

    private static void skipIfRenderingUnavailable(ToolResult result) {
        if (result.isError()) {
            String reason = result.text().toLowerCase(Locale.ROOT);
            boolean unavailable = reason.contains("opengl") || reason.contains("glx")
                    || reason.contains("graphicsconfiguration") || reason.contains("no suitable graphics configuration")
                    || reason.contains("offscreen rendering is not supported")
                    || reason.contains("off-screen rendering is not supported")
                    || reason.contains("3d rendering is not available");
            Assumptions.assumeFalse(unavailable,
                    "Video export needs Java3D/OpenGL under Xvfb: " + result.text());
        }
    }

    private static Map<String, byte[]> zipEntries(Path file) throws IOException {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(Files.readAllBytes(file)))) {
            for (ZipEntry entry; (entry = zip.getNextEntry()) != null;) {
                if (!entry.isDirectory()) {
                    entries.put(entry.getName(), zip.readAllBytes());
                }
            }
        }
        return entries;
    }

    private static String textEntry(Map<String, byte[]> entries, String extension) {
        return entries.entrySet().stream()
                .filter(entry -> entry.getKey().toLowerCase(Locale.ROOT).endsWith(extension))
                .map(entry -> new String(entry.getValue(), StandardCharsets.UTF_8))
                .findFirst()
                .orElseThrow(() -> new AssertionError("No " + extension + " in ZIP: " + entries.keySet()));
    }
}
