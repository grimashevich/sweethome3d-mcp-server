package com.sh3d.mcp.command.shape;

import com.eteks.sweethome3d.io.DefaultUserPreferences;
import com.eteks.sweethome3d.model.CatalogTexture;
import com.eteks.sweethome3d.model.Home;
import com.eteks.sweethome3d.model.HomePieceOfFurniture;
import com.eteks.sweethome3d.model.TexturesCategory;
import com.eteks.sweethome3d.model.UserPreferences;
import com.eteks.sweethome3d.tools.TemporaryURLContent;
import com.sh3d.mcp.bridge.HomeAccessor;
import com.sh3d.mcp.command.CommandRegistry;
import com.sh3d.mcp.command.handler.GenerateShapeHandler;
import com.sh3d.mcp.protocol.Request;
import com.sh3d.mcp.protocol.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.awt.Transparency;
import java.awt.color.ColorSpace;
import java.awt.image.BufferedImage;
import java.awt.image.ComponentColorModel;
import java.awt.image.DataBuffer;
import java.awt.image.IndexColorModel;
import java.awt.image.WritableRaster;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.JarURLConnection;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;
import java.util.zip.CRC32;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Specification tests for mesh texture input hardening and exported texture coordinates.
 */
class MeshTextureHardeningSpecTest {

    private static final long MAX_TEXTURE_FILE_BYTES = 32L * 1024 * 1024;
    private static final byte[] PNG_SIGNATURE = {
            (byte) 137, 80, 78, 71, 13, 10, 26, 10
    };

    @TempDir
    Path tempDir;

    @Test
    void rejectsTextureFileAboveSizeLimitWithoutChangingScene() throws Exception {
        Path texture = tempDir.resolve("texture.bin");
        try (RandomAccessFile file = new RandomAccessFile(texture.toFile(), "rw")) {
            file.setLength(MAX_TEXTURE_FILE_BYTES + 1024 * 1024);
        }
        assertTrue(Files.size(texture) > MAX_TEXTURE_FILE_BYTES);

        Result response = execute(texturedParams(texture.toString()));

        assertTrue(response.isError(), () -> "Expected an oversized texture error, got: " + response.getStatus());
        assertMessageContainsAny(response, "size", "limit", "large");
        assertTrue(response.sceneIsEmpty(), "An oversized texture must not add furniture");
    }

    @Test
    void rejectsImageAbovePixelLimitBeforeChangingScene() throws Exception {
        Path texture = tempDir.resolve("many-pixels.png");
        writeSolidPng(texture, 5000, 5000);
        assertTrue(Files.size(texture) < 1024 * 1024, "The synthetic PNG should stay small on disk");
        assertImageDimensions(texture, 5000, 5000);

        Result response = execute(texturedParams(texture.toString()));

        assertTrue(response.isError(), () -> "Expected a pixel limit error, got: " + response.getStatus());
        assertMessageContainsAny(response, "size", "pixels", "dimensions", "limit");
        assertTrue(response.sceneIsEmpty(), "An image above the pixel limit must not add furniture");
    }

    @Test
    void rejectsTextureWidthThatOverflowsTextureCoordinates() throws Exception {
        Path texture = createPng("width-overflow.png");
        Map<String, Object> params = texturedParams(texture.toString());
        params.put("uvs", largeUvs());
        params.put("textureWidth", 1e-38f);

        Result response = execute(params);

        assertTrue(response.isError(), () -> "Expected finite UV scaling, got: " + response.getStatus());
        assertMessageContainsAny(response, "texturewidth", "textureheight", "uvs", "finite");
        assertTrue(response.sceneIsEmpty(), "Non-finite texture coordinates must not add furniture");
    }

    @Test
    void rejectsTextureHeightThatOverflowsTextureCoordinates() throws Exception {
        Path texture = createPng("height-overflow.png");
        Map<String, Object> params = texturedParams(texture.toString());
        params.put("uvs", largeUvs());
        params.put("textureHeight", 1e-38f);

        Result response = execute(params);

        assertTrue(response.isError(), () -> "Expected finite UV scaling, got: " + response.getStatus());
        assertMessageContainsAny(response, "texturewidth", "textureheight", "uvs", "finite");
        assertTrue(response.sceneIsEmpty(), "Non-finite texture coordinates must not add furniture");
    }

    @ParameterizedTest
    @ValueSource(strings = {"textureWidth", "textureHeight", "both"})
    void explicitNullTextureSizesUseDefaults(String parameter) throws Exception {
        Path texture = createPng("null-" + parameter + ".png");
        Map<String, Object> params = texturedParams(texture.toString());
        if (parameter.equals("textureWidth") || parameter.equals("both")) {
            params.put("textureWidth", null);
        }
        if (parameter.equals("textureHeight") || parameter.equals("both")) {
            params.put("textureHeight", null);
        }

        Result response = execute(params);

        assertTrue(response.isOk(), () -> "Explicit null sizes should use defaults: " + response.getMessage());
        assertTexturedModel(response, 1.0f, 0.5f);
    }

    @ParameterizedTest
    @MethodSource("nonNumericTextureSizes")
    void rejectsNonNumericTextureSizeWithParameterName(String parameter, Object value) throws Exception {
        Path texture = createPng("invalid-" + parameter + ".png");
        Map<String, Object> params = texturedParams(texture.toString());
        params.put(parameter, value);

        Result response = execute(params);

        assertTrue(response.isError(), () -> "Expected an invalid " + parameter + " error");
        assertNotNull(response.getMessage());
        assertTrue(response.getMessage().contains(parameter),
                () -> "Error should name " + parameter + ": " + response.getMessage());
        assertTrue(response.sceneIsEmpty(), "Invalid texture sizes must not add furniture");
    }

    static Stream<Arguments> nonNumericTextureSizes() {
        return Stream.of("textureWidth", "textureHeight").flatMap(parameter ->
                Stream.<Object>of("abc", true, Arrays.asList(10))
                        .map(value -> Arguments.of(parameter, value)));
    }

    @Test
    void absoluteTexturePathWorksWithoutUserPreferences() throws Exception {
        Path texture = createPng("without-preferences.png");

        Result response = execute(texturedParams(texture.toString()), null, true);

        assertTrue(response.isOk(), () -> "A file texture should not require preferences: " + response.getMessage());
        assertEquals(1, response.furnitureCount());
    }

    @Test
    void fileTextureExportsMaterialImageAndScaledCoordinates() throws Exception {
        Path texture = createPng("file-texture.png");
        Map<String, Object> params = texturedParams(texture.toString());
        params.put("textureWidth", 50);
        params.put("textureHeight", 25);

        Result response = execute(params);

        assertTrue(response.isOk(), () -> "Valid file texture failed: " + response.getMessage());
        assertTexturedModel(response, 2.0f, 2.0f);
    }

    @Test
    void catalogTextureUsesCatalogDimensionsByDefault() throws Exception {
        Path texture = createPng("catalog-default.png");

        Result response = execute(texturedParams("Spec Tiles"), texture.toString(), false);

        assertTrue(response.isOk(), () -> "Valid catalog texture failed: " + response.getMessage());
        assertTexturedModel(response, 1.25f, 1.25f);
    }

    @Test
    void explicitTextureSizesOverrideCatalogDimensions() throws Exception {
        Path texture = createPng("catalog-override.png");
        Map<String, Object> params = texturedParams("Spec Tiles");
        params.put("textureWidth", 20);
        params.put("textureHeight", 10);

        Result response = execute(params, texture.toString(), false);

        assertTrue(response.isOk(), () -> "Catalog size override failed: " + response.getMessage());
        assertTexturedModel(response, 5.0f, 5.0f);
    }

    @Test
    void runtimeScenariosPreserveTurkishDefaultLocale() throws Exception {
        Locale previousDefault = Locale.getDefault();
        Locale previousDisplay = Locale.getDefault(Locale.Category.DISPLAY);
        Locale previousFormat = Locale.getDefault(Locale.Category.FORMAT);
        try {
            Locale turkish = new Locale("tr", "TR");
            Locale.setDefault(turkish);
            Locale.setDefault(Locale.Category.DISPLAY, turkish);
            Locale.setDefault(Locale.Category.FORMAT, turkish);
            assertEquals("\u0131", "I".toLowerCase());
            Path texture = createPng("turkish-locale.png");

            Result response = new Result(fullRuntimeCall(
                    texturedParams(texture.toString()), null, false, false));

            assertTrue(response.isOk(), () -> "A valid texture should succeed: " + response.getMessage());
            assertEquals("tr", Locale.getDefault().getLanguage());
            assertEquals("\u0131", "I".toLowerCase());
        } finally {
            Locale.setDefault(previousDefault);
            Locale.setDefault(Locale.Category.DISPLAY, previousDisplay);
            Locale.setDefault(Locale.Category.FORMAT, previousFormat);
        }
    }

    @Test
    void directoryTexturePathIsRejectedWithoutChangingScene() {
        Result response = execute(texturedParams(tempDir.toString()));

        assertTrue(response.isError());
        assertTrue(response.sceneIsEmpty(), "A directory path must not add furniture");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   "})
    void emptyOrBlankTexturePathIsRejectedWithoutChangingScene(String texture) {
        Result response = execute(texturedParams(texture));

        assertTrue(response.isError());
        assertTrue(response.sceneIsEmpty(), "A blank texture path must not add furniture");
    }

    @Test
    void grayscaleAlphaNonPotTextureExportsReadableModel() throws Exception {
        Path texture = createGrayscaleAlphaPng("grayscale-alpha-6x6.png");

        Result response = execute(texturedParams(texture.toString()));

        assertTrue(response.isOk(), () -> "Grayscale+alpha PNG should be supported: " + response.getMessage());
        assertTexturedModel(response, 1.0f, 0.5f);
    }

    @Test
    void indexedNonPotTexturePreservesRgbAndAlpha() throws Exception {
        Path texture = createIndexedAlphaPng("indexed-alpha-6x6.png", 0x80123456);

        Result response = execute(texturedParams(texture.toString()));

        assertTrue(response.isOk(), () -> "Indexed PNG with alpha should be supported: " + response.getMessage());
        assertTexturedModel(response, 1.0f, 0.5f);
        BufferedImage exported = readExportedImage(response);
        int argb = exported.getRGB(exported.getWidth() / 2, exported.getHeight() / 2);
        assertChannelClose(0x12, (argb >>> 16) & 0xFF, "red");
        assertChannelClose(0x34, (argb >>> 8) & 0xFF, "green");
        assertChannelClose(0x56, argb & 0xFF, "blue");
        assertChannelClose(0x80, (argb >>> 24) & 0xFF, "alpha");
    }

    @Test
    void zeroFrameGifReturnsControlledErrorWithoutChangingScene() throws Exception {
        Path texture = tempDir.resolve("zero-frames.gif");
        Files.write(texture, new byte[]{
                'G', 'I', 'F', '8', '9', 'a',
                1, 0, 1, 0, 0, 0, 0, 0x3B
        });
        assertEquals(14, Files.size(texture));

        Result response = execute(texturedParams(texture.toString()));

        assertControlledErrorWithoutSceneChanges(response);
    }

    @Test
    void nullCatalogTextureImageReturnsControlledErrorWithoutChangingScene() {
        Result response = execute(texturedParams("Empty Texture"), null, false, true);

        assertControlledErrorWithoutSceneChanges(response);
    }

    @ParameterizedTest
    @MethodSource("textureSizesWithoutTexture")
    void rejectsTextureSizesWithoutTextureOrUvs(String parameter, Object value) {
        Map<String, Object> params = meshParams();
        params.put(parameter, value);

        Result response = execute(params);

        assertTrue(response.isError(), () -> "Expected " + parameter + " to require texture and uvs");
        assertNotNull(response.getMessage());
        String lowerMessage = response.getMessage().toLowerCase(Locale.ROOT);
        assertTrue(response.getMessage().contains(parameter)
                        || (lowerMessage.contains("texture") && lowerMessage.contains("uvs")),
                () -> "Error should name " + parameter + " or require texture and uvs: " + response.getMessage());
        assertTrue(response.sceneIsEmpty(), "Texture sizes without a texture must not add furniture");
    }

    static Stream<Arguments> textureSizesWithoutTexture() {
        return Stream.of(
                Arguments.of("textureWidth", -10),
                Arguments.of("textureHeight", "abc"),
                Arguments.of("textureHeight", 50));
    }

    @Test
    void explicitNullTextureSizesWithoutTextureCreateUntexturedMesh() {
        Map<String, Object> params = meshParams();
        params.put("textureWidth", null);
        params.put("textureHeight", null);

        Result response = execute(params);

        assertTrue(response.isOk(), () -> "Explicit null sizes should be ignored: " + response.getMessage());
        assertEquals(1, response.furnitureCount());
        String obj = textEntry(response.getArchive(), ".obj");
        String mtl = textEntry(response.getArchive(), ".mtl");
        assertFalse(obj.lines().anyMatch(line -> line.startsWith("vt ")), "Untextured mesh should not export vt");
        assertFalse(mtl.lines().anyMatch(line -> line.startsWith("map_Kd ")),
                "Untextured mesh should not reference a material image");
    }

    @ParameterizedTest
    @MethodSource("nonPositiveTextureSizes")
    void rejectsNonPositiveTextureSizeWithTexture(String parameter, Object value) throws Exception {
        Path texture = createPng("non-positive-" + parameter + "-" + value + ".png");
        Map<String, Object> params = texturedParams(texture.toString());
        params.put(parameter, value);

        Result response = execute(params);

        assertTrue(response.isError(), () -> "Expected an invalid " + parameter + " error");
        assertNotNull(response.getMessage());
        assertTrue(response.getMessage().contains(parameter),
                () -> "Error should name " + parameter + ": " + response.getMessage());
        assertTrue(response.sceneIsEmpty(), "Invalid texture sizes must not add furniture");
    }

    static Stream<Arguments> nonPositiveTextureSizes() {
        return Stream.of(
                Arguments.of("textureWidth", -10),
                Arguments.of("textureHeight", 0),
                Arguments.of("textureHeight", -5));
    }

    @Test
    void boxModeWarnsAboutAllIgnoredMeshTextureParameters() {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("mode", "box");
        params.put("width", 10);
        params.put("depth", 20);
        params.put("height", 30);
        params.put("texture", "unused.png");
        params.put("uvs", Arrays.asList(
                Arrays.asList(0.0, 0.0),
                Arrays.asList(1.0, 0.0),
                Arrays.asList(0.0, 1.0)));
        params.put("textureWidth", 50);

        Result response = execute(params);

        assertTrue(response.isOk(), () -> "Box creation should succeed: " + response.getMessage());
        assertEquals(1, response.furnitureCount());
        List<String> warnings = response.getWarnings();
        for (String parameter : Arrays.asList("texture", "uvs", "textureWidth")) {
            assertTrue(warnings.stream().anyMatch(warning ->
                            warning.matches("(?s).*\\b" + parameter + "\\b.*")),
                    () -> "Warnings should list ignored parameter " + parameter + ": " + warnings);
        }
    }

    @Test
    void textureAndWallThicknessSchemaDescriptionsDeclareIncompatibility() {
        GenerateShapeHandler handler = new GenerateShapeHandler();

        assertMutualExclusionDescription(propertyDescription(handler, "texture"), "wallThickness");
        assertMutualExclusionDescription(propertyDescription(handler, "wallThickness"), "texture");
    }

    @Test
    void uvsSchemaRequiresAtLeastThreeCoordinates() {
        GenerateShapeHandler handler = new GenerateShapeHandler();
        @SuppressWarnings("unchecked")
        Map<String, Object> properties = (Map<String, Object>) handler.getSchema().get("properties");
        @SuppressWarnings("unchecked")
        Map<String, Object> uvs = (Map<String, Object>) properties.get("uvs");

        Object minItems = uvs.get("minItems");
        assertTrue(minItems instanceof Number, "uvs should declare numeric minItems");
        assertEquals(3, ((Number) minItems).intValue());
    }

    @Test
    void nonPotTextureRetainsSourceDimensionsAndCenterPixel() throws Exception {
        Path texture = tempDir.resolve("center-stripe-5x5.png");
        BufferedImage source = new BufferedImage(5, 5, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < source.getHeight(); y++) {
            source.setRGB(2, y, 0xFFFF0000);
        }
        assertTrue(ImageIO.write(source, "png", texture.toFile()));
        assertImageDimensions(texture, 5, 5);

        Result response = execute(texturedParams(texture.toString()));

        assertTrue(response.isOk(), () -> "A valid non-POT texture should be accepted: " + response.getMessage());
        BufferedImage exported = readExportedImage(response);
        int center = exported.getRGB(2, 2);
        assertAll(
                () -> assertEquals(5, exported.getWidth(), "The exported texture should retain its source width"),
                () -> assertEquals(5, exported.getHeight(), "The exported texture should retain its source height"),
                () -> assertTrue(((center >>> 16) & 0xFF) >= 250, "The center pixel should remain red"),
                () -> assertTrue(((center >>> 8) & 0xFF) <= 5, "The center pixel should have no green component"),
                () -> assertTrue((center & 0xFF) <= 5, "The center pixel should have no blue component"));
    }

    @Test
    void textureSizeSchemaTypesAllowExplicitNull() {
        GenerateShapeHandler handler = new GenerateShapeHandler();
        @SuppressWarnings("unchecked")
        Map<String, Object> properties = (Map<String, Object>) handler.getSchema().get("properties");
        for (String property : Arrays.asList("textureWidth", "textureHeight")) {
            @SuppressWarnings("unchecked")
            Map<String, Object> definition = (Map<String, Object>) properties.get(property);
            assertNotNull(definition, "Schema should contain " + property);
            assertEquals(Arrays.asList("number", "null"), definition.get("type"),
                    () -> property + " should accept an explicit null");
        }
    }

    @Test
    void rejectsTextureWithAnyNonNullColorWithoutChangingScene() throws Exception {
        Path texture = createPng("texture-with-invalid-color.png");

        assertAll(
                () -> assertTextureWithColorIsRejected(texture, true),
                () -> assertTextureWithColorIsRejected(texture, Collections.singletonList(1)));
    }

    @Test
    void acceptsTextureAtSizeLimitAndRejectsOneByteMore() throws Exception {
        Path texture = createPng("size-limit-boundary.png");
        try (RandomAccessFile file = new RandomAccessFile(texture.toFile(), "rw")) {
            file.setLength(MAX_TEXTURE_FILE_BYTES);
        }
        assertEquals(MAX_TEXTURE_FILE_BYTES, Files.size(texture));

        Result accepted = execute(texturedParams(texture.toString()));
        assertTrue(accepted.isOk(), () -> "A readable texture at the size limit should be accepted: "
                + accepted.getMessage());
        assertEquals(1, accepted.furnitureCount());

        try (RandomAccessFile file = new RandomAccessFile(texture.toFile(), "rw")) {
            file.setLength(MAX_TEXTURE_FILE_BYTES + 1);
        }
        Result rejected = execute(texturedParams(texture.toString()));
        assertTrue(rejected.isError(), () -> "A texture one byte above the size limit should be rejected: "
                + rejected.getStatus());
        assertNotNull(rejected.getMessage());
        assertTrue(rejected.getMessage().contains("32 MB"),
                () -> "The error should state the 32 MB limit: " + rejected.getMessage());
        assertTrue(rejected.sceneIsEmpty(), "A texture above the size limit must not add furniture");
    }

    private void assertTextureWithColorIsRejected(Path texture, Object color) {
        Map<String, Object> params = texturedParams(texture.toString());
        params.put("color", color);

        Result response = execute(params);

        assertTrue(response.isError(), () -> "Texture combined with color " + color + " should be rejected");
        assertMessageContainsAny(response, "color", "texture");
        assertTrue(response.sceneIsEmpty(), "Texture combined with any non-null color must not add furniture");
    }

    private Result execute(Map<String, Object> params) {
        return execute(params, null, false);
    }

    private Result execute(Map<String, Object> params, String catalogImage, boolean withoutPreferences) {
        return execute(params, catalogImage, withoutPreferences, false);
    }

    private Result execute(Map<String, Object> params, String catalogImage,
                           boolean withoutPreferences, boolean nullCatalogImage) {
        return new Result(fullRuntimeCall(params, catalogImage, withoutPreferences, nullCatalogImage));
    }

    private static Map<String, Object> fullRuntimeCall(Map<String, Object> params, String catalogImage,
                                                        boolean withoutPreferences, boolean nullCatalogImage) {
        try {
            Class<?> runtime = Class.forName("com.sh3d.mcp.command.handler.FullSh3dRuntime");
            Method call = runtime.getDeclaredMethod("call", String.class, String.class, Object[].class);
            call.setAccessible(true);
            Object[] scenarioArguments = {params, catalogImage, withoutPreferences, nullCatalogImage};
            Object[] callArguments = {RuntimeScenarios.class.getName(), "run", scenarioArguments};
            @SuppressWarnings("unchecked")
            Map<String, Object> result = (Map<String, Object>) call.invoke(null, callArguments);
            return result;
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException) {
                throw (RuntimeException) cause;
            }
            if (cause instanceof Error) {
                throw (Error) cause;
            }
            throw new IllegalStateException(cause);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Full Sweet Home 3D runtime is not available", e);
        }
    }

    private Map<String, Object> meshParams() {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("mode", "mesh");
        params.put("vertices", Arrays.asList(
                Arrays.asList(0.0, 0.0, 0.0),
                Arrays.asList(100.0, 0.0, 0.0),
                Arrays.asList(0.0, 100.0, 0.0)));
        params.put("triangles", Arrays.asList(Arrays.asList(0, 1, 2)));
        return params;
    }

    private Map<String, Object> texturedParams(String texture) {
        Map<String, Object> params = meshParams();
        params.put("texture", texture);
        params.put("uvs", Arrays.asList(
                Arrays.asList(0.0, 0.0),
                Arrays.asList(100.0, 50.0),
                Arrays.asList(0.0, 0.0)));
        return params;
    }

    private List<List<Double>> largeUvs() {
        return Arrays.asList(
                Arrays.asList(0.0, 0.0),
                Arrays.asList(100000.0, 0.0),
                Arrays.asList(0.0, 100000.0));
    }

    private Path createPng(String fileName) throws IOException {
        Path texture = tempDir.resolve(fileName);
        BufferedImage image = new BufferedImage(4, 4, BufferedImage.TYPE_INT_RGB);
        image.setRGB(0, 0, 0x336699);
        assertTrue(ImageIO.write(image, "png", texture.toFile()));
        return texture;
    }

    private Path createGrayscaleAlphaPng(String fileName) throws IOException {
        Path texture = tempDir.resolve(fileName);
        ComponentColorModel colorModel = new ComponentColorModel(
                ColorSpace.getInstance(ColorSpace.CS_GRAY), true, false,
                Transparency.TRANSLUCENT, DataBuffer.TYPE_BYTE);
        WritableRaster raster = WritableRaster.createInterleavedRaster(
                DataBuffer.TYPE_BYTE, 6, 6, 2, null);
        for (int y = 0; y < raster.getHeight(); y++) {
            for (int x = 0; x < raster.getWidth(); x++) {
                raster.setSample(x, y, 0, 96);
                raster.setSample(x, y, 1, 160);
            }
        }
        BufferedImage image = new BufferedImage(colorModel, raster, false, null);
        assertTrue(ImageIO.write(image, "png", texture.toFile()));
        assertPngColorType(texture, 4);
        return texture;
    }

    private Path createIndexedAlphaPng(String fileName, int argb) throws IOException {
        Path texture = tempDir.resolve(fileName);
        IndexColorModel colorModel = new IndexColorModel(8, 1,
                new byte[]{(byte) (argb >>> 16)},
                new byte[]{(byte) (argb >>> 8)},
                new byte[]{(byte) argb},
                new byte[]{(byte) (argb >>> 24)});
        BufferedImage image = new BufferedImage(6, 6, BufferedImage.TYPE_BYTE_INDEXED, colorModel);
        assertTrue(ImageIO.write(image, "png", texture.toFile()));
        assertPngColorType(texture, 3);
        assertEquals(argb, ImageIO.read(texture.toFile()).getRGB(3, 3),
                "The indexed source image should retain its RGB and alpha values");
        return texture;
    }

    private static void assertPngColorType(Path texture, int expectedColorType) throws IOException {
        byte[] bytes = Files.readAllBytes(texture);
        assertTrue(bytes.length > 25 && Arrays.equals(PNG_SIGNATURE, Arrays.copyOf(bytes, 8)));
        assertEquals(expectedColorType, bytes[25], "Unexpected PNG color type");
    }

    private static BufferedImage readExportedImage(Result response) throws IOException {
        for (Map.Entry<String, byte[]> entry : response.getArchive().entrySet()) {
            if (isImage(entry.getKey(), entry.getValue())) {
                return ImageIO.read(new ByteArrayInputStream(entry.getValue()));
            }
        }
        throw new AssertionError("No readable image in " + response.getArchive().keySet());
    }

    private static void assertChannelClose(int expected, int actual, String channel) {
        assertTrue(Math.abs(expected - actual) <= 4,
                () -> "Expected " + channel + " close to " + expected + ", got " + actual);
    }

    private void assertTexturedModel(Result response, float expectedU, float expectedV) {
        assertEquals(1, response.furnitureCount(), "One textured mesh should be added");
        Map<String, byte[]> archive = response.getArchive();
        String obj = textEntry(archive, ".obj");
        String mtl = textEntry(archive, ".mtl");

        assertTrue(mtl.lines().anyMatch(line -> line.startsWith("map_Kd ")),
                () -> "MTL should reference a texture: " + mtl);
        assertTrue(obj.lines().anyMatch(line -> hasTextureCoordinate(line, expectedU, expectedV)),
                () -> "OBJ should contain vt " + expectedU + " " + expectedV + ": " + obj);
        assertTrue(archive.entrySet().stream().anyMatch(entry -> isImage(entry.getKey(), entry.getValue())),
                () -> "Model archive should contain a readable texture image: " + archive.keySet());
    }

    private static String textEntry(Map<String, byte[]> archive, String extension) {
        return archive.entrySet().stream()
                .filter(entry -> entry.getKey().toLowerCase(Locale.ROOT).endsWith(extension))
                .map(entry -> new String(entry.getValue(), StandardCharsets.UTF_8))
                .findFirst()
                .orElseThrow(() -> new AssertionError("No " + extension + " entry in " + archive.keySet()));
    }

    private static boolean hasTextureCoordinate(String line, float expectedU, float expectedV) {
        if (!line.startsWith("vt ")) {
            return false;
        }
        String[] coordinates = line.trim().split("\\s+");
        if (coordinates.length < 3) {
            return false;
        }
        try {
            return Math.abs(Float.parseFloat(coordinates[1]) - expectedU) <= 1e-3f
                    && Math.abs(Float.parseFloat(coordinates[2]) - expectedV) <= 1e-3f;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static boolean isImage(String name, byte[] bytes) {
        String lowerName = name.toLowerCase(Locale.ROOT);
        if (!lowerName.endsWith(".png") && !lowerName.endsWith(".jpg")
                && !lowerName.endsWith(".jpeg") && !lowerName.endsWith(".gif")
                && !lowerName.endsWith(".bmp")) {
            return false;
        }
        try {
            return ImageIO.read(new ByteArrayInputStream(bytes)) != null;
        } catch (IOException e) {
            return false;
        }
    }

    private static String propertyDescription(GenerateShapeHandler handler, String property) {
        @SuppressWarnings("unchecked")
        Map<String, Object> properties = (Map<String, Object>) handler.getSchema().get("properties");
        @SuppressWarnings("unchecked")
        Map<String, Object> definition = (Map<String, Object>) properties.get(property);
        assertNotNull(definition, "Schema should contain " + property);
        Object description = definition.get("description");
        assertNotNull(description, "Schema property should have a description: " + property);
        return description.toString();
    }

    private static void assertMutualExclusionDescription(String description, String otherProperty) {
        String lowerDescription = description.toLowerCase(Locale.ROOT);
        assertTrue(lowerDescription.contains(otherProperty.toLowerCase(Locale.ROOT)),
                () -> "Description should mention " + otherProperty + ": " + description);
        assertTrue(Arrays.asList("cannot", "not", "incompatible", "mutually exclusive", "instead of")
                        .stream().anyMatch(lowerDescription::contains),
                () -> "Description should declare incompatibility with " + otherProperty + ": " + description);
    }

    private static void assertControlledErrorWithoutSceneChanges(Result response) {
        assertTrue(response.isError(), () -> "Expected a controlled texture error, got: " + response.getStatus());
        assertNotNull(response.getMessage());
        assertFalse(response.getMessage().startsWith("Internal error:"),
                () -> "Texture decoding errors should not be reported as internal errors: " + response.getMessage());
        assertTrue(response.sceneIsEmpty(), "An unreadable texture must not add furniture");
    }

    private static void assertMessageContainsAny(Result response, String... fragments) {
        assertNotNull(response.getMessage());
        String message = response.getMessage().toLowerCase(Locale.ROOT);
        assertTrue(Arrays.stream(fragments).anyMatch(message::contains),
                () -> "Error should mention " + Arrays.toString(fragments) + ": " + response.getMessage());
    }

    private static void assertImageDimensions(Path texture, int width, int height) throws IOException {
        try (ImageInputStream input = ImageIO.createImageInputStream(texture.toFile())) {
            Iterator<ImageReader> readers = ImageIO.getImageReaders(input);
            assertTrue(readers.hasNext(), "The synthetic PNG must have an ImageIO reader");
            ImageReader reader = readers.next();
            try {
                reader.setInput(input);
                assertEquals(width, reader.getWidth(0));
                assertEquals(height, reader.getHeight(0));
            } finally {
                reader.dispose();
            }
        }
    }

    private static void writeSolidPng(Path path, int width, int height) throws IOException {
        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        byte[] scanline = new byte[width + 1];
        try (DeflaterOutputStream deflater = new DeflaterOutputStream(compressed)) {
            for (int y = 0; y < height; y++) {
                deflater.write(scanline);
            }
        }

        ByteArrayOutputStream headerBytes = new ByteArrayOutputStream();
        try (DataOutputStream header = new DataOutputStream(headerBytes)) {
            header.writeInt(width);
            header.writeInt(height);
            header.writeByte(8);
            header.writeByte(0);
            header.writeByte(0);
            header.writeByte(0);
            header.writeByte(0);
        }

        try (DataOutputStream output = new DataOutputStream(
                new BufferedOutputStream(Files.newOutputStream(path)))) {
            output.write(PNG_SIGNATURE);
            writePngChunk(output, "IHDR", headerBytes.toByteArray());
            writePngChunk(output, "IDAT", compressed.toByteArray());
            writePngChunk(output, "IEND", new byte[0]);
        }
    }

    private static void writePngChunk(DataOutputStream output, String type, byte[] data) throws IOException {
        byte[] typeBytes = type.getBytes(StandardCharsets.US_ASCII);
        output.writeInt(data.length);
        output.write(typeBytes);
        output.write(data);
        CRC32 crc = new CRC32();
        crc.update(typeBytes);
        crc.update(data);
        output.writeInt((int) crc.getValue());
    }

    private static final class Result {
        private final Map<String, Object> values;

        Result(Map<String, Object> values) {
            this.values = values;
        }

        boolean isOk() {
            return Boolean.TRUE.equals(values.get("ok"));
        }

        boolean isError() {
            return !isOk();
        }

        String getStatus() {
            return isOk() ? "ok" : "error";
        }

        String getMessage() {
            return (String) values.get("message");
        }

        int furnitureCount() {
            return ((Number) values.get("furniture")).intValue();
        }

        boolean sceneIsEmpty() {
            return furnitureCount() == 0;
        }

        @SuppressWarnings("unchecked")
        List<String> getWarnings() {
            Map<String, Object> data = (Map<String, Object>) values.get("data");
            assertNotNull(data, "A successful command should return data");
            Object warnings = data.get("_warnings");
            assertNotNull(warnings, "Ignored parameters should be reported in _warnings");
            return (List<String>) warnings;
        }

        @SuppressWarnings("unchecked")
        Map<String, byte[]> getArchive() {
            Object archive = values.get("archive");
            assertNotNull(archive, "A generated model archive should be available");
            return (Map<String, byte[]>) archive;
        }
    }

    /** Runs with the same isolated Java 3D runtime used by the other full-model tests. */
    static final class RuntimeScenarios {
        private RuntimeScenarios() {
        }

        static Map<String, Object> run(Map<String, Object> params, String catalogImage,
                                       boolean withoutPreferences, boolean nullCatalogImage) throws Exception {
            Home home = new Home();
            UserPreferences preferences = null;
            if (!withoutPreferences) {
                Locale all = Locale.getDefault();
                Locale display = Locale.getDefault(Locale.Category.DISPLAY);
                Locale format = Locale.getDefault(Locale.Category.FORMAT);
                try {
                    preferences = new DefaultUserPreferences();
                } finally {
                    Locale.setDefault(all);
                    Locale.setDefault(Locale.Category.DISPLAY, display);
                    Locale.setDefault(Locale.Category.FORMAT, format);
                }
            }
            if (catalogImage != null) {
                CatalogTexture texture = new CatalogTexture("Spec Tiles",
                        new TemporaryURLContent(Paths.get(catalogImage).toUri().toURL()), 80f, 40f);
                preferences.getTexturesCatalog().add(new TexturesCategory("Specification"), texture);
            }
            if (nullCatalogImage) {
                CatalogTexture texture = new CatalogTexture("Empty Texture", null, 80f, 40f);
                preferences.getTexturesCatalog().add(new TexturesCategory("Specification"), texture);
            }
            HomeAccessor accessor = new HomeAccessor(home, preferences);
            CommandRegistry registry = new CommandRegistry();
            registry.register("generate_shape", new GenerateShapeHandler());
            Response response = registry.dispatch(new Request("generate_shape", params), accessor);

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("ok", response.isOk());
            result.put("message", response.getMessage());
            result.put("data", response.getData());
            result.put("furniture", home.getFurniture().size());
            if (!home.getFurniture().isEmpty()) {
                result.put("archive", readModelArchive(home.getFurniture().get(0)));
            }
            return result;
        }

        private static Map<String, byte[]> readModelArchive(HomePieceOfFurniture piece) throws IOException {
            TemporaryURLContent content = (TemporaryURLContent) piece.getModel();
            JarURLConnection connection = (JarURLConnection) content.getURL().openConnection();
            Map<String, byte[]> entries = new LinkedHashMap<>();
            try (InputStream input = connection.getJarFileURL().openStream();
                 ZipInputStream zip = new ZipInputStream(input)) {
                for (ZipEntry entry; (entry = zip.getNextEntry()) != null; ) {
                    if (!entry.isDirectory()) {
                        entries.put(entry.getName(), zip.readAllBytes());
                    }
                }
            }
            return entries;
        }
    }
}
