package com.sh3d.mcp.command.handler;

import java.util.Locale;
import com.sh3d.mcp.command.SchemaValidatedHandler;
import com.sh3d.mcp.command.util.ColorParser;
import com.sh3d.mcp.command.util.LabelStyleUtil;

import com.eteks.sweethome3d.model.Home;
import com.eteks.sweethome3d.model.Label;
import com.eteks.sweethome3d.model.TextStyle;
import com.eteks.sweethome3d.model.UserPreferences;
import com.sh3d.mcp.bridge.HomeAccessor;
import com.sh3d.mcp.protocol.Request;
import com.sh3d.mcp.command.util.ValidationUtil;
import com.sh3d.mcp.protocol.Response;

import static com.sh3d.mcp.command.util.SchemaUtil.enumProp;
import com.sh3d.mcp.command.util.SchemaBuilder;

import java.util.Map;
import com.sh3d.mcp.command.util.FormatUtil;

/**
 * Обработчик команды "add_label".
 * Добавляет текстовую метку (аннотацию) на 2D-план.
 */
public class AddLabelHandler extends SchemaValidatedHandler {

    @Override
    protected Response executeValidated(Request request, HomeAccessor accessor) {
        String finiteError = ValidationUtil.validateFiniteInputs(request.getParams(),
                "x", "y", "angle", "fontSize", "elevation", "pitch");
        if (finiteError != null) {
            return Response.error(finiteError);
        }

        Map<String, Object> params = request.getParams();

        // Required: text
        String text = request.getString("text");
        if (text == null || text.isEmpty()) {
            return Response.error("Missing required parameter: 'text'");
        }

        // Required: x, y
        Object xVal = params.get("x");
        Object yVal = params.get("y");
        if (!(xVal instanceof Number) || !(yVal instanceof Number)) {
            return Response.error("Missing required numeric parameters: 'x' and 'y'");
        }
        float x = ((Number) xVal).floatValue();
        float y = ((Number) yVal).floatValue();

        // Optional: color
        ColorParser.ColorResult colorResult = ColorParser.parseNullable(params, "color");
        if (colorResult != null && colorResult.hasError()) {
            return Response.error(colorResult.error);
        }

        // Optional: outlineColor
        ColorParser.ColorResult outlineColorResult = ColorParser.parseNullable(params, "outlineColor");
        if (outlineColorResult != null && outlineColorResult.hasError()) {
            return Response.error(outlineColorResult.error);
        }

        // Optional: angle (degrees)
        float angle = request.getFloat("angle", 0f);

        // Optional: elevation
        float elevation = request.getFloat("elevation", 0f);

        // Optional: pitch (degrees, nullable)
        Float pitch = null;
        boolean hasPitch = params.containsKey("pitch");
        if (hasPitch) {
            Object pitchVal = params.get("pitch");
            if (pitchVal instanceof Number) {
                pitch = (float) Math.toRadians(((Number) pitchVal).floatValue());
            }
            // null pitch = horizontal (on plan) — leave as null
        }

        // Явные свойства стиля проверяются до изменения сцены.
        Float fontSize = null;
        Boolean bold = null;
        Boolean italic = null;
        TextStyle.Alignment alignment = TextStyle.Alignment.CENTER;
        if (params.containsKey("fontSize")) {
            fontSize = request.getFloat("fontSize");
            bold = request.getBoolean("bold");
            italic = request.getBoolean("italic");

            String alignStr = request.getString("alignment");
            if (alignStr != null) {
                try {
                    alignment = TextStyle.Alignment.valueOf(alignStr.toUpperCase(Locale.ROOT));
                } catch (IllegalArgumentException e) {
                    return Response.error("Invalid alignment: '" + alignStr
                            + "'. Expected LEFT, CENTER, or RIGHT");
                }
            }
        }

        final ColorParser.ColorResult finalColor = colorResult;
        final ColorParser.ColorResult finalOutlineColor = outlineColorResult;
        final Float finalPitch = pitch;
        final boolean setPitch = hasPitch;
        final Float finalFontSize = fontSize;
        final Boolean finalBold = bold;
        final Boolean finalItalic = italic;
        final TextStyle.Alignment finalAlignment = alignment;

        Map<String, Object> data = accessor.runOnEDT(() -> {
            Home home = accessor.getHome();

            Label label = new Label(text, x, y);

            if (angle != 0f) {
                label.setAngle((float) Math.toRadians(angle));
            }

            if (finalColor != null) {
                label.setColor(finalColor.clear ? null : finalColor.value);
            }

            if (finalOutlineColor != null) {
                label.setOutlineColor(finalOutlineColor.clear ? null : finalOutlineColor.value);
            }

            if (elevation != 0f) {
                label.setElevation(elevation);
            }

            if (setPitch) {
                label.setPitch(finalPitch);
            }

            UserPreferences preferences = accessor.getUserPreferences();
            // Как в LabelController.createLabel: шрифт настроек сам по себе требует стиля.
            if ((preferences != null && preferences.getDefaultFontName() != null)
                    || finalFontSize != null || finalPitch != null) {
                TextStyle style = LabelStyleUtil.defaultStyle(preferences);
                if (finalFontSize != null) {
                    style = style.deriveStyle(finalFontSize);
                    if (finalBold != null) {
                        style = style.deriveBoldStyle(finalBold);
                    }
                    if (finalItalic != null) {
                        style = style.deriveItalicStyle(finalItalic);
                    }
                    style = style.deriveStyle(finalAlignment);
                }
                label.setStyle(style);
            }

            home.addLabel(label);

            return FormatUtil.buildLabelDetails(label);
        });

        return Response.ok(data);
    }

    @Override
    public String getDescription() {
        return "Add a text label (annotation) to the 2D plan. "
                + "Labels can display room names, dimensions, notes, or any text. "
                + "Coordinates are in centimeters. "
                + "Optionally set font size, style, color, rotation angle, and 3D elevation.";
    }

    @Override
    public Map<String, Object> getSchema() {
        // alignment: enum with default — use raw escape hatch
        Map<String, Object> alignProp = enumProp(
                "Text alignment (requires fontSize). Default: CENTER",
                "LEFT", "CENTER", "RIGHT");
        alignProp.put("default", "CENTER");

        return SchemaBuilder.create()
                .requiredString("text", "Label text content (e.g. 'Living Room', '5.0m', 'Entry')")
                .requiredNumber("x", "X position in centimeters")
                .requiredNumber("y", "Y position in centimeters")
                .nullableString("color",
                        "Text color as hex '#RRGGBB' (e.g. '#000000' for black), or null for default")
                .nullableString("outlineColor",
                        "Outline color as hex '#RRGGBB', or null for no outline")
                .numberWithDefault("angle", "Rotation angle in degrees (clockwise)", 0)
                .number("fontSize", "Font size in points (e.g. 18, 24, 36); a TextStyle is created when fontSize "
                        + "or a non-null pitch is set, or preferences specify a default font name")
                .boolWithDefault("bold", "Bold text (requires fontSize)", false)
                .boolWithDefault("italic", "Italic text (requires fontSize)", false)
                .raw("alignment", alignProp)
                .numberWithDefault("elevation", "Elevation in 3D view (cm). 0 = on the floor", 0)
                .nullableNumber("pitch",
                        "Pitch angle in degrees for 3D view. null = flat on plan (default). "
                                + "90 = vertical (like a wall sign)")
                .build();
    }

}
