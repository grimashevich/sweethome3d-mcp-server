package com.sh3d.mcp.command.handler;

import com.eteks.sweethome3d.model.Home;
import com.eteks.sweethome3d.model.Label;
import com.eteks.sweethome3d.model.TextStyle;
import com.eteks.sweethome3d.model.UserPreferences;
import com.sh3d.mcp.bridge.HomeAccessor;
import com.sh3d.mcp.protocol.Request;
import com.sh3d.mcp.protocol.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Стиль подписи по умолчанию — со шрифтом из настроек.
 *
 * <p>Эталон — Sweet Home 3D 7.5, {@code LabelController.createLabel()} (байткод): при создании подписи стиль
 * строится так: {@code style = preferences.getDefaultTextStyle(Label.class)}; если имя шрифта задано —
 * {@code style = style.deriveStyle(fontName)}; затем размер и выравнивание. Имя шрифта в режиме создания —
 * {@code preferences.getDefaultFontName()} (конструктор контроллера). То есть стиль, который SH3D даёт новой
 * подписи, несёт шрифт по умолчанию из настроек, если он задан.
 *
 * <ul>
 *   <li>{@code add_label} — как {@code createLabel}: стиль создаётся, если задан шрифт по умолчанию, или
 *       {@code fontSize}, или {@code pitch}; он строится от {@code getDefaultTextStyle(Label.class)}, затем
 *       {@code deriveStyle(getDefaultFontName())} (если не {@code null}), размер, выравнивание. При шрифте по
 *       умолчанию стиль со шрифтом получает и подпись без {@code fontSize}/{@code pitch}.</li>
 *   <li>{@code modify_label} у подписи без своего стиля строит стиль от того же стиля по умолчанию — со
 *       шрифтом по умолчанию. Осознанное отличие от
 *       {@code LabelController.doModifyLabels}: там подписи без стиля шрифт не вписывается (остаётся
 *       {@code null}); здесь вписывается, чтобы план и 3D рисовали подпись одним шрифтом.</li>
 *   <li>{@code getDefaultFontName() == null} — как сейчас: имя шрифта в стиле не задано, подпись без
 *       {@code fontSize}/{@code pitch} — без стиля.</li>
 *   <li>Шрифт, уже заданный подписи её собственным стилем, не перетирается: {@code modify_label} у подписи
 *       со стилем меняет только переданные поля (описание команды: «a label without its own text style starts
 *       from Sweet Home 3D's default label style» — от стиля по умолчанию строится только подпись без стиля).
 *       Явного параметра шрифта у команд нет.</li>
 * </ul>
 * Шрифт на плане SH3D подставляет сам ({@code PlanComponent.getFont}: нет имени в стиле — шрифт по умолчанию из
 * настроек), а 3D-подпись ({@code Label3D}) берёт имя шрифта только из стиля — без него рисует шрифтом
 * интерфейса. Поэтому различие видно у подписей с {@code pitch}.
 */
class LabelDefaultFontTest {

    private static final String DEFAULT_FONT = "Test Default Font";

    private Home home;
    private UserPreferences preferences;
    private HomeAccessor accessor;

    @BeforeEach
    void setUp() {
        home = new Home();
        preferences = Sh3dPreferences.create();
        preferences.setDefaultFontName(DEFAULT_FONT);
        accessor = new HomeAccessor(home, preferences);
    }

    // ==================== add_label ====================

    @Test
    void labelCreatedWithPitchGetsTheDefaultFontOfThePreferences() {
        Label label = addLabel(params("text", "Exit", "x", 100.0, "y", 200.0, "pitch", 90.0));

        TextStyle defaults = preferences.getDefaultTextStyle(Label.class);
        assertNotNull(label.getStyle(), "SH3D displays a label in 3D only with a style");
        assertEquals(DEFAULT_FONT, label.getStyle().getFontName(),
                "the default label style must carry the preferences' default font, as in LabelController");
        assertEquals(defaults.getFontSize(), label.getStyle().getFontSize(), 0f);
        assertEquals(defaults.isBold(), label.getStyle().isBold());
        assertEquals(defaults.isItalic(), label.getStyle().isItalic());
        assertEquals(defaults.getAlignment(), label.getStyle().getAlignment());
    }

    @Test
    void labelCreatedWithAFontSizeGetsTheDefaultFontOfThePreferences() {
        Label label = addLabel(params("text", "Exit", "x", 100.0, "y", 200.0, "fontSize", 24.0));

        TextStyle defaults = preferences.getDefaultTextStyle(Label.class);
        assertStyle(defaults.deriveStyle(DEFAULT_FONT).deriveStyle(24f).deriveStyle(TextStyle.Alignment.CENTER),
                label.getStyle());
    }

    @Test
    void labelCreatedWithAFullStyleGetsTheDefaultFontOfThePreferences() {
        Label label = addLabel(params("text", "Exit", "x", 100.0, "y", 200.0, "fontSize", 24.0, "bold", true,
                "italic", true, "alignment", "LEFT"));

        assertStyle(new TextStyle(DEFAULT_FONT, 24f, true, true, TextStyle.Alignment.LEFT), label.getStyle());
    }

    /** Как в {@code createLabel}: заданный шрифт по умолчанию сам по себе — повод создать стиль. */
    @Test
    void labelCreatedWithoutStyleParametersGetsAStyleWithTheDefaultFont() {
        Label label = addLabel(params("text", "Exit", "x", 100.0, "y", 200.0));

        assertStyle(preferences.getDefaultTextStyle(Label.class).deriveStyle(DEFAULT_FONT), label.getStyle());
    }

    /** Как {@code deriveStyle(fontName)} в SH3D: шрифт настроек заменяет шрифт стиля по умолчанию. */
    @Test
    void defaultFontReplacesTheFontOfTheDefaultTextStyle() {
        UserPreferences prefs = mock(UserPreferences.class);
        when(prefs.getDefaultTextStyle(Label.class))
                .thenReturn(new TextStyle("Serif", 27f, true, true, TextStyle.Alignment.LEFT));
        when(prefs.getDefaultFontName()).thenReturn(DEFAULT_FONT);
        accessor = new HomeAccessor(home, prefs);

        Label label = addLabel(params("text", "Exit", "x", 100.0, "y", 200.0, "pitch", 90.0));

        assertStyle(new TextStyle(DEFAULT_FONT, 27f, true, true, TextStyle.Alignment.LEFT), label.getStyle());
    }

    // ==================== Шрифта по умолчанию нет ====================

    @Test
    void withoutADefaultFontTheLabelStyleHasNoFontName() {
        preferences.setDefaultFontName(null);

        Label label = addLabel(params("text", "Exit", "x", 100.0, "y", 200.0, "pitch", 90.0));

        assertStyle(preferences.getDefaultTextStyle(Label.class), label.getStyle());
        assertNull(label.getStyle().getFontName());
    }

    @Test
    void withoutADefaultFontALabelWithoutStyleParametersHasNoStyle() {
        preferences.setDefaultFontName(null);

        Label label = addLabel(params("text", "Exit", "x", 100.0, "y", 200.0));

        assertNull(label.getStyle(), "as before");
    }

    @Test
    void withoutADefaultFontALabelWithAFontSizeHasNoFontName() {
        preferences.setDefaultFontName(null);

        Label label = addLabel(params("text", "Exit", "x", 100.0, "y", 200.0, "fontSize", 24.0));

        assertNotNull(label.getStyle());
        assertNull(label.getStyle().getFontName(), "as before");
        assertEquals(24f, label.getStyle().getFontSize(), 0f);
    }

    // ==================== modify_label у подписи без своего стиля ====================

    static Stream<Arguments> styleChanges() {
        return Stream.of(
                Arguments.of("fontSize", 30.0),
                Arguments.of("bold", true),
                Arguments.of("italic", true),
                Arguments.of("alignment", "RIGHT"),
                Arguments.of("pitch", 90.0));
    }

    @ParameterizedTest(name = "{0} = {1}")
    @MethodSource("styleChanges")
    void labelWithoutStyleStartsFromTheDefaultStyleWithTheDefaultFont(String key, Object value) {
        Label label = new Label("Hall", 100, 300);
        home.addLabel(label);

        modifyLabel(label, key, value);

        assertNotNull(label.getStyle());
        assertEquals(DEFAULT_FONT, label.getStyle().getFontName(),
                "F1m: a label without its own style starts from the default label style, with the default font");
    }

    @Test
    void labelWithoutStyleKeepsTheOtherDefaultsWhenOnlyTheSizeChanges() {
        Label label = new Label("Hall", 100, 300);
        home.addLabel(label);

        modifyLabel(label, "fontSize", 30.0);

        TextStyle defaults = preferences.getDefaultTextStyle(Label.class);
        assertStyle(defaults.deriveStyle(DEFAULT_FONT).deriveStyle(30f), label.getStyle());
    }

    @Test
    void withoutADefaultFontModifyLabelStartsFromTheDefaultStyleAsBefore() {
        preferences.setDefaultFontName(null);
        Label label = new Label("Hall", 100, 300);
        home.addLabel(label);

        modifyLabel(label, "fontSize", 30.0);

        assertStyle(preferences.getDefaultTextStyle(Label.class).deriveStyle(30f), label.getStyle());
        assertNull(label.getStyle().getFontName());
    }

    /** Без изменения стиля подпись без стиля так и остаётся без стиля. */
    @Test
    void modifyingOtherPropertiesDoesNotGiveTheLabelAStyle() {
        Label label = new Label("Hall", 100, 300);
        home.addLabel(label);

        modifyLabel(label, "x", 150.0);

        assertNull(label.getStyle());
    }

    // ==================== Свой стиль подписи не перетирается ====================

    @ParameterizedTest(name = "{0} = {1}")
    @MethodSource("styleChanges")
    void fontOfTheLabelsOwnStyleIsKept(String key, Object value) {
        Label label = new Label("Hall", 100, 300);
        label.setStyle(new TextStyle("Own Font", 20f, false, false));
        home.addLabel(label);

        modifyLabel(label, key, value);

        assertEquals("Own Font", label.getStyle().getFontName(), "the label's own font must stay");
    }

    /** Свой стиль без имени шрифта тоже остаётся своим: от стиля по умолчанию строится только подпись без стиля. */
    @Test
    void ownStyleWithoutAFontNameIsNotRebasedOnTheDefaultStyle() {
        Label label = new Label("Hall", 100, 300);
        label.setStyle(new TextStyle(20f));
        home.addLabel(label);

        modifyLabel(label, "bold", true);

        assertStyle(new TextStyle(20f).deriveBoldStyle(true), label.getStyle());
    }

    // ==================== Helpers ====================

    private static void assertStyle(TextStyle expected, TextStyle actual) {
        assertEquals(describe(expected), describe(actual));
    }

    private static String describe(TextStyle style) {
        return style == null ? "no style" : "font=" + style.getFontName() + " size=" + style.getFontSize()
                + " bold=" + style.isBold() + " italic=" + style.isItalic() + " alignment=" + style.getAlignment();
    }

    private Label addLabel(Map<String, Object> params) {
        int before = home.getLabels().size();
        Response response = new AddLabelHandler().execute(new Request("add_label", params), accessor);
        assertTrue(response.isOk(), response.getMessage());
        assertEquals(before + 1, home.getLabels().size());
        Label added = null;
        for (Label label : home.getLabels()) {
            if (label.getId().equals(response.getData().get("id"))) {
                added = label;
            }
        }
        assertNotNull(added, "add_label must report the id of the new label");
        return added;
    }

    private void modifyLabel(Label label, String key, Object value) {
        Response response = new ModifyLabelHandler().execute(
                new Request("modify_label", params("id", label.getId(), key, value)), accessor);
        assertTrue(response.isOk(), response.getMessage());
    }

    private static Map<String, Object> params(Object... keyValues) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            map.put((String) keyValues[i], keyValues[i + 1]);
        }
        return map;
    }
}
