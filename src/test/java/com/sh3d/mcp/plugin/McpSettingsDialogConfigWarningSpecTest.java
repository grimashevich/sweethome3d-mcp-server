package com.sh3d.mcp.plugin;

import com.eteks.sweethome3d.model.Home;
import com.sh3d.mcp.bridge.HomeAccessor;
import com.sh3d.mcp.command.CommandRegistry;
import com.sh3d.mcp.config.PluginConfig;
import com.sh3d.mcp.http.HttpMcpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;

import javax.swing.JCheckBox;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.SwingUtilities;
import java.awt.Color;
import java.awt.Component;
import java.awt.Container;
import java.awt.Frame;
import java.awt.GraphicsEnvironment;
import java.lang.reflect.Constructor;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.ResourceBundle;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.mockStatic;

/** Диалог показывает красное предупреждение о конфигурации и скрывает его после сохранения выбора токена. */
class McpSettingsDialogConfigWarningSpecTest {
    @TempDir Path home;
    private final Map<String, String> saved = new LinkedHashMap<>();
    private final List<McpSettingsDialog> dialogs = new ArrayList<>();
    private ResourceBundle bundle;

    @BeforeEach
    void isolate() {
        for (String key : new String[] {"user.home", PluginConfig.REQUIRE_TOKEN_PROPERTY,
                "sh3d.mcp.port", "sh3d.mcp.autoStart", "sh3d.mcp.logLevel"}) saved.put(key, System.getProperty(key));
        assumeFalse(GraphicsEnvironment.isHeadless(), "Требуется дисплей xvfb-run");
        assumeTrue(System.getenv("APPDATA") == null || System.getenv("APPDATA").isEmpty(), "Требуется пустой APPDATA");
        System.setProperty("user.home", home.toString());
        saved.keySet().stream().filter(k -> !k.equals("user.home")).forEach(System::clearProperty);
        assumeTrue(PluginConfig.resolveTokenPath().startsWith(home), "Требуется временная папка плагинов");
        bundle = ResourceBundle.getBundle("com.sh3d.mcp.plugin.McpPlugin", Locale.ROOT);
    }

    @AfterEach
    void cleanup() throws Exception {
        try {
            onEdt(() -> { dialogs.forEach(McpSettingsDialog::dispose); return null; });
        } finally {
            saved.forEach((k, v) -> { if (v == null) System.clearProperty(k); else System.setProperty(k, v); });
        }
    }

    private static <T> T onEdt(Callable<T> work) throws Exception {
        FutureTask<T> task = new FutureTask<>(work);
        SwingUtilities.invokeAndWait(task);
        return task.get();
    }

    private static List<Component> descendants(Component root) {
        List<Component> result = new ArrayList<>();
        result.add(root);
        if (root instanceof Container) {
            for (Component child : ((Container) root).getComponents()) result.addAll(descendants(child));
        }
        return result;
    }

    private static JLabel visibleWarning(McpSettingsDialog dialog) {
        List<Component> named = new ArrayList<>();
        for (Component component : descendants(dialog)) {
            if ("tokenWarningLabel".equals(component.getName()) && component.isShowing()) named.add(component);
        }
        assertEquals(1, named.size(), "Нужна одна видимая метка с именем tokenWarningLabel");
        assertInstanceOf(JLabel.class, named.get(0));
        JLabel label = (JLabel) named.get(0);
        assertTrue(label.isShowing(), "Метка должна быть видна в открытом окне");
        return label;
    }

    private static void assertNoVisibleWarning(McpSettingsDialog dialog) {
        for (Component component : descendants(dialog)) {
            if ("tokenWarningLabel".equals(component.getName())) assertFalse(component.isShowing());
        }
    }

    private HttpMcpServer server(boolean requireToken) throws Exception {
        PluginConfig.saveRequireToken(requireToken);
        return new HttpMcpServer(PluginConfig.load(w -> { }), new CommandRegistry(), new HomeAccessor(new Home(), null));
    }

    private McpSettingsDialog warningDialog(HttpMcpServer server, List<String> warnings) throws Exception {
        Constructor<McpSettingsDialog> constructor;
        try {
            constructor = McpSettingsDialog.class.getConstructor(Frame.class, HttpMcpServer.class,
                    ResourceBundle.class, List.class);
        } catch (NoSuchMethodException e) {
            return fail("Нет конструктора McpSettingsDialog(Frame, HttpMcpServer, ResourceBundle, List<String>)", e);
        }
        return onEdt(() -> {
            McpSettingsDialog dialog = constructor.newInstance(null, server, bundle, warnings);
            dialogs.add(dialog);
            dialog.setVisible(true);
            return dialog;
        });
    }

    @Test
    void nonEmptyWarningsAreVisibleInRedWithLocalizedIntroductionAndEveryMessage() throws Exception {
        List<String> warnings = List.of("Cannot read first-config-marker; token is required",
                "Invalid second-value-marker; token is required");
        McpSettingsDialog dialog = warningDialog(server(false), warnings);
        onEdt(() -> {
            JLabel label = visibleWarning(dialog);
            assertTrue(label.getText().contains(bundle.getString("dialog.token.configWarning")), label.getText());
            for (String warning : warnings) assertTrue(label.getText().contains(warning), label.getText());
            Color color = label.getForeground();
            assertTrue(color.getRed() >= 150 && color.getGreen() <= 100 && color.getBlue() <= 100,
                    "Предупреждение должно быть красным: " + color);
            return null;
        });
    }

    @Test
    void explicitEmptyListHasNoVisibleWarning() throws Exception {
        McpSettingsDialog dialog = warningDialog(server(false), List.of());
        onEdt(() -> { assertNoVisibleWarning(dialog); return null; });
    }

    @Test
    void legacyConstructorHasNoVisibleWarning() throws Exception {
        HttpMcpServer server = server(false);
        onEdt(() -> {
            McpSettingsDialog dialog = new McpSettingsDialog(null, server, bundle);
            dialogs.add(dialog);
            dialog.setVisible(true);
            assertNoVisibleWarning(dialog);
            return null;
        });
    }

    @ParameterizedTest(name = "Битое свойство: {0}")
    @ValueSource(strings = {"\\u123z", "C:\\users\\alice"})
    void malformedFileRollsBackTokenCheckboxAndKeepsWarningAndOriginalBytes(String malformed) throws Exception {
        HttpMcpServer server = server(true);
        Path file = PluginConfig.resolveTokenPath().resolveSibling("sh3d-mcp.properties");
        byte[] original = ("sh3d.mcp.requireToken=true\ncustom.invalid=" + malformed + "\n")
                .getBytes(StandardCharsets.ISO_8859_1);
        Files.write(file, original);
        // Предупреждение передаём отдельно, чтобы ошибка загрузки не скрывала проверку отката галочки.
        McpSettingsDialog dialog = warningDialog(server,
                List.of("Could not read configuration file '" + file + "'; token authentication is required"));
        JCheckBox checkbox = onEdt(() -> {
            JCheckBox found = descendants(dialog).stream().filter(c -> c instanceof JCheckBox)
                    .map(c -> (JCheckBox) c).filter(c -> bundle.getString("dialog.token.require").equals(c.getText()))
                    .findFirst().orElseThrow(() -> new AssertionError("Нет галочки режима токена"));
            assertTrue(found.isEnabled());
            assertTrue(found.isSelected());
            return found;
        });
        // Заглушка остаётся в потоке Swing и во время ожидания возможного асинхронного сохранения.
        MockedStatic<JOptionPane> panes = onEdt(() -> mockStatic(JOptionPane.class));
        try {
            RuntimeException clickFailure = onEdt(() -> {
                try {
                    checkbox.doClick();
                    return null;
                } catch (RuntimeException error) {
                    return error;
                }
            });
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (clickFailure == null && System.nanoTime() < deadline) {
                if (onEdt(checkbox::isSelected) && server.isRequireToken()) break;
                Thread.sleep(25);
            }
            assertAll(
                    () -> assertNull(clickFailure, "Ошибка файла должна обрабатываться диалогом"),
                    () -> assertTrue(onEdt(checkbox::isSelected), "Неудачное сохранение откатывает галочку"),
                    () -> assertTrue(server.isRequireToken(), "Неудачное сохранение откатывает режим сервера"),
                    () -> onEdt(() -> {
                        assertTrue(visibleWarning(dialog).getText().contains(file.toString()));
                        return null;
                    }),
                    () -> assertArrayEquals(original, Files.readAllBytes(file), "Битый файл не перезаписывается"));
        } finally {
            onEdt(() -> { panes.close(); return null; });
        }
    }

    @ParameterizedTest(name = "Первоначальный режим токена: {0}")
    @ValueSource(booleans = {false, true})
    void successfullySavingChangedTokenCheckboxHidesWarning(boolean original) throws Exception {
        HttpMcpServer server = server(original);
        McpSettingsDialog dialog = warningDialog(server, List.of("Cannot read config-marker; token is required"));
        onEdt(() -> {
            visibleWarning(dialog);
            JCheckBox checkbox = descendants(dialog).stream().filter(c -> c instanceof JCheckBox)
                    .map(c -> (JCheckBox) c).filter(c -> bundle.getString("dialog.token.require").equals(c.getText()))
                    .findFirst().orElseThrow(() -> new AssertionError("Нет галочки режима токена"));
            assertTrue(checkbox.isEnabled());
            assertEquals(original, checkbox.isSelected());
            checkbox.doClick();
            return null;
        });
        // Ожидаем успешного сохранения; контракт не требует выполнять файловую запись прямо в обработчике кнопки.
        Path configFile = PluginConfig.resolveTokenPath().resolveSibling("sh3d-mcp.properties");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        boolean saved = false;
        boolean hidden = false;
        do {
            Properties properties = new Properties();
            try (java.io.InputStream input = Files.newInputStream(configFile)) { properties.load(input); }
            saved = Boolean.toString(!original).equals(properties.getProperty(PluginConfig.REQUIRE_TOKEN_PROPERTY));
            hidden = onEdt(() -> descendants(dialog).stream().noneMatch(component ->
                    "tokenWarningLabel".equals(component.getName()) && component.isShowing()));
            if (saved && hidden && server.isRequireToken() == !original) break;
            Thread.sleep(25);
        } while (System.nanoTime() < deadline);
        assertTrue(saved, "Изменённый режим должен быть сохранён в файл");
        assertEquals(!original, server.isRequireToken());
        assertTrue(hidden, "После успешного сохранения предупреждение должно быть скрыто");
    }
}
