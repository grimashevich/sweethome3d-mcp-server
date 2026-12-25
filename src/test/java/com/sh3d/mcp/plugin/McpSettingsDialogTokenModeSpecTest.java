package com.sh3d.mcp.plugin;

import com.eteks.sweethome3d.model.Home;
import com.sh3d.mcp.bridge.HomeAccessor;
import com.sh3d.mcp.command.CommandRegistry;
import com.sh3d.mcp.config.ClaudeDesktopConfigurator;
import com.sh3d.mcp.config.PluginConfig;
import com.sh3d.mcp.http.HttpMcpServer;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;

import javax.swing.AbstractButton;
import javax.swing.JOptionPane;
import javax.swing.JTextArea;
import java.awt.Component;
import java.awt.GraphicsEnvironment;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.ResourceBundle;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.*;

/**
 * Диалог настроек передаёт текущий режим токена в настройку Claude Desktop: кнопка Auto-configure пишет
 * {@code --header-file} только при включённом токене, предпросмотр JSON — так же (диалог не должен
 * звать настройку без режима). Конфигурация Claude Desktop перенаправлена во временный домашний каталог;
 * окна подтверждения и сообщения заменены статической заглушкой.
 */
class McpSettingsDialogTokenModeSpecTest {

    @TempDir
    Path home;

    private static Object field(Object owner, String name) throws Exception {
        Field f = McpSettingsDialog.class.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(owner);
    }

    @ParameterizedTest(name = "requireToken={0}")
    @ValueSource(booleans = {false, true})
    void autoConfigureWritesTheEntryForTheCurrentTokenMode(boolean requireToken) throws Exception {
        assumeFalse(GraphicsEnvironment.isHeadless(), "the dialog needs a display (xvfb-run)");
        String savedHome = System.getProperty("user.home");
        System.setProperty("user.home", home.toString());
        McpSettingsDialog dialog = null;
        try {
            Path config = ClaudeDesktopConfigurator.resolveConfigPath();
            assumeTrue(config != null && config.startsWith(home),
                    "config path not redirected into the temp home (XDG_CONFIG_HOME set?)");
            PluginConfig pluginConfig = mock(PluginConfig.class);
            when(pluginConfig.getPort()).thenReturn(9877);
            when(pluginConfig.getTokenPath()).thenReturn(home.resolve("plugins").resolve("sh3d-mcp.token"));
            when(pluginConfig.isRequireToken()).thenReturn(requireToken);
            HttpMcpServer server = new HttpMcpServer(pluginConfig, new CommandRegistry(),
                    new HomeAccessor(new Home(), null));
            ResourceBundle bundle = ResourceBundle.getBundle("com.sh3d.mcp.plugin.McpPlugin", Locale.ENGLISH);

            try (MockedStatic<JOptionPane> panes = mockStatic(JOptionPane.class)) {
                panes.when(() -> JOptionPane.showConfirmDialog(any(Component.class), any(), any(), anyInt(), anyInt()))
                        .thenReturn(JOptionPane.OK_OPTION);
                dialog = new McpSettingsDialog(null, server, bundle);

                String preview = ((JTextArea) field(dialog, "jsonArea")).getText();
                assertEquals(requireToken, preview.contains("--header-file"), "JSON preview: " + preview);

                ((AbstractButton) field(dialog, "configureButton")).doClick();
            }

            assertTrue(Files.exists(config), "Auto-configure must write the Claude Desktop config");
            String written = new String(Files.readAllBytes(config), StandardCharsets.UTF_8);
            assertEquals(requireToken, written.contains("--header-file"), "auto-configured entry: " + written);
            assertEquals(requireToken, written.contains("sh3d-mcp.token.headers"), written);
            assertFalse(written.contains("Bearer"), "the token must never be written to the client config");
        } finally {
            if (dialog != null) {
                dialog.dispose();
            }
            System.setProperty("user.home", savedHome);
        }
    }
}
