package com.sh3d.mcp.command.util;

import com.eteks.sweethome3d.model.Label;
import com.eteks.sweethome3d.model.TextStyle;
import com.eteks.sweethome3d.model.UserPreferences;

/** Общий стиль подписи по умолчанию, в том числе для отображения в 3D. */
public final class LabelStyleUtil {

    /** Размер шрифта подписи по умолчанию в Sweet Home 3D (UserPreferences.DEFAULT_TEXT_STYLE). */
    private static final float DEFAULT_FONT_SIZE = 18f;

    private LabelStyleUtil() {
    }

    /** Стиль и шрифт из настроек для подписи без собственного стиля. */
    public static TextStyle defaultStyle(UserPreferences preferences) {
        TextStyle style = preferences != null ? preferences.getDefaultTextStyle(Label.class) : null;
        if (style == null) {
            style = new TextStyle(DEFAULT_FONT_SIZE);
        }
        String fontName = preferences != null ? preferences.getDefaultFontName() : null;
        return fontName != null ? style.deriveStyle(fontName) : style;
    }
}
