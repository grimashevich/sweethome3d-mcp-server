package com.sh3d.mcp.command.shape;

import com.eteks.sweethome3d.j3d.OBJWriter;
import com.eteks.sweethome3d.model.CatalogPieceOfFurniture;
import com.eteks.sweethome3d.model.HomePieceOfFurniture;
import com.eteks.sweethome3d.tools.OperatingSystem;
import com.eteks.sweethome3d.tools.TemporaryURLContent;
import com.sh3d.mcp.bridge.HomeAccessor;
import com.sh3d.mcp.command.util.FormatUtil;
import com.sh3d.mcp.command.util.HomeFurnitureFactory;
import com.sh3d.mcp.protocol.Request;
import com.sh3d.mcp.protocol.Response;

import javax.media.j3d.Appearance;
import javax.media.j3d.BranchGroup;
import javax.media.j3d.Material;
import javax.media.j3d.Shape3D;
import javax.media.j3d.Texture;
import javax.media.j3d.TextureAttributes;
import javax.media.j3d.TransparencyAttributes;
import javax.vecmath.Color3f;
import javax.vecmath.Point3f;
import javax.vecmath.TexCoord2f;

import com.sun.j3d.utils.geometry.GeometryInfo;
import com.sun.j3d.utils.geometry.NormalGenerator;
import com.sun.j3d.utils.image.ImageException;
import com.sun.j3d.utils.image.TextureLoader;

import java.awt.AlphaComposite;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.File;
import java.net.URL;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Shared utilities for shape generators (extrude and mesh modes).
 * Package-private: used only by ExtrudeShapeGenerator, MeshShapeGenerator,
 * and GenerateShapeHandler.
 */
public final class ShapeGeneratorSupport {

    private static final Logger LOG = Logger.getLogger(ShapeGeneratorSupport.class.getName());

    private ShapeGeneratorSupport() {
    }

    /**
     * Creates a standard Appearance with Material for shape generators.
     */
    public static Appearance createAppearance(float transparency) {
        Appearance appearance = new Appearance();
        appearance.setMaterial(new Material(
                new Color3f(0.2f, 0.2f, 0.2f),
                new Color3f(),
                new Color3f(1.0f, 1.0f, 1.0f),
                new Color3f(),
                0));
        if (transparency > 0) {
            appearance.setTransparencyAttributes(
                    new TransparencyAttributes(TransparencyAttributes.NICEST, transparency));
        }
        return appearance;
    }

    /**
     * Adds a Shape3D with auto-generated normals to the BranchGroup.
     */
    public static void addShapeToRoot(BranchGroup root, Point3f[] coords, float transparency) {
        GeometryInfo geometryInfo = new GeometryInfo(GeometryInfo.TRIANGLE_ARRAY);
        geometryInfo.setCoordinates(coords);
        new NormalGenerator((float)(Math.PI / 3)).generateNormals(geometryInfo);

        root.addChild(new Shape3D(geometryInfo.getIndexedGeometryArray(), createAppearance(transparency)));
    }

    /**
     * Adds a textured Shape3D with auto-generated normals to the BranchGroup.
     * {@code texCoords} runs parallel to {@code coords}, in texture repeats; the image
     * repeats beyond [0, 1] and is written into the exported model with the geometry.
     *
     * @throws IllegalArgumentException if the texture image cannot be normalized or loaded
     */
    public static void addTexturedShapeToRoot(BranchGroup root, Point3f[] coords, TexCoord2f[] texCoords,
                                              BufferedImage image, float transparency) {
        Texture texture;
        try {
            BufferedImage normalized = normalizeTextureImage(image);
            texture = new TextureLoader(normalized, TextureLoader.ALLOW_NON_POWER_OF_TWO).getTexture();
        } catch (ImageException e) {
            LOG.log(Level.WARNING, "Failed to build texture image", e);
            throw new IllegalArgumentException("Could not build texture image: " + e.getMessage(), e);
        } catch (OutOfMemoryError e) {
            LOG.log(Level.SEVERE, "Out of memory building texture image", e);
            throw new IllegalArgumentException("Texture image is too large to process (out of memory)", e);
        }
        if (texture == null) {
            throw new IllegalArgumentException("Could not build texture image");
        }

        GeometryInfo geometryInfo = new GeometryInfo(GeometryInfo.TRIANGLE_ARRAY);
        geometryInfo.setCoordinates(coords);
        geometryInfo.setTextureCoordinateParams(1, 2);
        geometryInfo.setTextureCoordinates(0, texCoords);
        new NormalGenerator((float)(Math.PI / 3)).generateNormals(geometryInfo);

        texture.setBoundaryModeS(Texture.WRAP);
        texture.setBoundaryModeT(Texture.WRAP);
        TextureAttributes textureAttributes = new TextureAttributes();
        textureAttributes.setTextureMode(TextureAttributes.MODULATE);
        Appearance appearance = createAppearance(transparency);
        appearance.setTexture(texture);
        appearance.setTextureAttributes(textureAttributes);

        root.addChild(new Shape3D(geometryInfo.getIndexedGeometryArray(), appearance));
    }

    /**
     * Normalizes non-standard BufferedImage types (such as TYPE_CUSTOM grayscale+alpha
     * or TYPE_BYTE_INDEXED) to TYPE_INT_ARGB / TYPE_INT_RGB so Java 3D TextureLoader
     * can scale and upload them without failing or dropping alpha.
     */
    private static BufferedImage normalizeTextureImage(BufferedImage image) {
        switch (image.getType()) {
            case BufferedImage.TYPE_INT_RGB:
            case BufferedImage.TYPE_INT_ARGB:
            case BufferedImage.TYPE_3BYTE_BGR:
            case BufferedImage.TYPE_4BYTE_ABGR:
            case BufferedImage.TYPE_BYTE_GRAY:
                return image;
            default:
                int targetType = image.getColorModel().hasAlpha()
                        ? BufferedImage.TYPE_INT_ARGB
                        : BufferedImage.TYPE_INT_RGB;
                BufferedImage normalized = new BufferedImage(image.getWidth(), image.getHeight(), targetType);
                Graphics2D g = normalized.createGraphics();
                try {
                    g.setComposite(AlphaComposite.Src);
                    g.drawImage(image, 0, 0, null);
                } finally {
                    g.dispose();
                }
                return normalized;
        }
    }

    /**
     * Exports J3D scene to OBJ ZIP, creates furniture piece with position and optional angle,
     * then adds it to Home.
     *
     * @param angle rotation in degrees; 0 or NaN means no rotation
     */
    public static Response exportAndAddToScene(BranchGroup root, String name,
                                         float posX, float posY, float angle,
                                         float width, float depth, float modelHeight,
                                         float elevation, float transparency,
                                         Integer color, HomeAccessor accessor) {
        try {
            String safeName = name.replaceAll("[^a-zA-Z0-9_-]", "_");
            File tempZipFile = OperatingSystem.createTemporaryFile(safeName, ".zip");
            String objFile = safeName + ".obj";
            OBJWriter.writeNodeInZIPFile(root, tempZipFile, 0, objFile,
                    "Generated by SH3D MCP Plugin");

            URL zipUrl = new URL("jar:" + tempZipFile.toURI().toURL() + "!/" + objFile);
            TemporaryURLContent modelContent = new TemporaryURLContent(zipUrl);

            final String finalName = name;
            final float fw = Math.max(width, 0.1f);
            final float fd = Math.max(depth, 0.1f);
            final float fh = Math.max(modelHeight, 0.1f);

            HomePieceOfFurniture placed = accessor.runOnEDT(() -> {
                CatalogPieceOfFurniture catalogPiece = new CatalogPieceOfFurniture(
                        null, finalName, null, null, modelContent,
                        fw, fd, fh, 0, true, null, null, true, null, null);
                HomePieceOfFurniture piece = HomeFurnitureFactory.create(catalogPiece);
                piece.setX(posX);
                piece.setY(posY);
                piece.setElevation(elevation);
                if (!Float.isNaN(angle) && angle != 0) {
                    piece.setAngle((float) Math.toRadians(angle));
                }
                if (color != null) {
                    piece.setColor(color);
                }
                accessor.getHome().addPieceOfFurniture(piece);
                return piece;
            });

            Map<String, Object> data = FormatUtil.buildFurnitureInfo(placed);
            return Response.ok(data);

        } catch (Exception e) {
            LOG.log(Level.WARNING, "Failed to generate shape", e);
            return Response.error("Failed to generate shape: " + e.getMessage());
        }
    }

    /**
     * Parses color from request (supports integer and hex string formats).
     * Returns null if the color parameter is absent, not a recognized type,
     * or the hex string is invalid.
     */
    public static Integer parseColor(Request request) {
        Object colorRaw = request.getParams().get("color");
        if (colorRaw == null) return null;
        if (colorRaw instanceof Number) {
            return ((Number) colorRaw).intValue();
        }
        if (colorRaw instanceof String) {
            String hex = ((String) colorRaw).trim();
            if (hex.startsWith("#")) hex = hex.substring(1);
            if (hex.startsWith("0x") || hex.startsWith("0X")) hex = hex.substring(2);
            if (hex.isEmpty()) return null;
            try {
                return Integer.parseInt(hex, 16);
            } catch (NumberFormatException e) {
                LOG.warning("Invalid color format: '" + colorRaw + "'");
                return null;
            }
        }
        return null;
    }

    public static float toFloat(Object obj) {
        if (obj instanceof Number) return ((Number) obj).floatValue();
        return Float.parseFloat(obj.toString());
    }

    public static int toInt(Object obj) {
        if (obj instanceof Number) return ((Number) obj).intValue();
        return Integer.parseInt(obj.toString());
    }
}
