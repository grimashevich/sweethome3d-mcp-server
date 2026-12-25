package com.sh3d.mcp.plugin;

import com.sh3d.mcp.config.McpClientConfigGenerator.ClientPreset;
import com.sh3d.mcp.config.McpClientConfigGenerator;
import com.sh3d.mcp.config.PluginConfig;
import com.sh3d.mcp.http.HttpMcpServer;
import com.sh3d.mcp.server.ServerState;
import com.sh3d.mcp.server.ServerStateListener;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;

import javax.swing.AbstractButton;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPasswordField;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.SwingUtilities;
import java.awt.Color;
import java.awt.Component;
import java.awt.Container;
import java.awt.GraphicsEnvironment;
import java.awt.Rectangle;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.MessageFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.ResourceBundle;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class McpSettingsDialogUniversalSpecTest {

    private static final String BASE_RESOURCE = "/com/sh3d/mcp/plugin/McpPlugin.properties";
    private static final String[] LOCALE_SUFFIXES = {
        "_bg", "_cs", "_de", "_el", "_es", "_fr", "_hu", "_it", "_ja",
        "_nl", "_pl", "_pt", "_pt_BR", "_ru", "_sv", "_vi", "_zh_CN", "_zh_TW"
    };
    private static final String[] REMOVED_KEYS = {
        "dialog.button.autoConfigure", "dialog.button.autoConfigure.tooltip",
        "dialog.configure.confirm.title", "dialog.configure.confirm.message",
        "dialog.configure.success.title", "dialog.configure.created.message",
        "dialog.configure.updated.message", "dialog.configure.error"
    };

    @TempDir
    Path home;

    private String savedHome;
    private String savedRequireToken;
    private boolean propertiesModified;

    @BeforeEach
    void saveProperties() {
        savedHome = System.getProperty("user.home");
        savedRequireToken = System.getProperty(PluginConfig.REQUIRE_TOKEN_PROPERTY);
        propertiesModified = false;
    }

    @AfterEach
    void restoreProperties() {
        if (propertiesModified) {
            restoreProperty("user.home", savedHome);
            restoreProperty(PluginConfig.REQUIRE_TOKEN_PROPERTY, savedRequireToken);
            propertiesModified = false;
        }
    }

    private void requireDisplay() {
        assumeFalse(GraphicsEnvironment.isHeadless(), "the dialog needs a display");
        propertiesModified = true;
        System.setProperty("user.home", home.toString());
        System.clearProperty(PluginConfig.REQUIRE_TOKEN_PROPERTY);
        Path tokenPath = PluginConfig.resolveTokenPath();
        assumeTrue(tokenPath != null && tokenPath.startsWith(home), "the plugin path must be isolated");
    }

    private static void restoreProperty(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    private static <T> T onEdt(Callable<T> work) throws Exception {
        if (SwingUtilities.isEventDispatchThread()) {
            return work.call();
        }
        FutureTask<T> task = new FutureTask<>(work);
        SwingUtilities.invokeAndWait(task);
        try {
            return task.get();
        } catch (ExecutionException error) {
            Throwable cause = error.getCause();
            if (cause instanceof Exception) {
                throw (Exception) cause;
            }
            if (cause instanceof Error) {
                throw (Error) cause;
            }
            throw error;
        }
    }

    private static List<Component> descendants(Component root) {
        List<Component> result = new ArrayList<>();
        result.add(root);
        if (root instanceof Container) {
            for (Component child : ((Container) root).getComponents()) {
                result.addAll(descendants(child));
            }
        }
        return result;
    }

    private static <T extends Component> T named(McpSettingsDialog dialog, String name, Class<T> type) {
        List<Component> matches = new ArrayList<>();
        for (Component component : descendants(dialog)) {
            if (name.equals(component.getName())) {
                matches.add(component);
            }
        }
        assertEquals(1, matches.size(), "expected one component named " + name);
        return assertInstanceOf(type, matches.get(0));
    }

    private static JTextField portField(McpSettingsDialog dialog) {
        List<JTextField> fields = new ArrayList<>();
        for (Component component : descendants(dialog)) {
            if (component instanceof JTextField && !(component instanceof JPasswordField)) {
                JTextField field = (JTextField) component;
                if (field.isEditable() && "9877".equals(field.getText())) {
                    fields.add(field);
                }
            }
        }
        assertEquals(1, fields.size(), "expected one editable server port field");
        return fields.get(0);
    }

    private static JCheckBox tokenCheckBox(McpSettingsDialog dialog, ResourceBundle bundle) {
        for (Component component : descendants(dialog)) {
            if (component instanceof JCheckBox
                    && bundle.getString("dialog.token.require").equals(((JCheckBox) component).getText())) {
                return (JCheckBox) component;
            }
        }
        return fail("token requirement checkbox not found");
    }

    private static HttpMcpServer server(ServerState state) {
        HttpMcpServer server = mock(HttpMcpServer.class);
        when(server.getPort()).thenReturn(9877);
        when(server.getState()).thenReturn(state);
        when(server.isRequireToken()).thenReturn(false);
        return server;
    }

    private static ResourceBundle bundle() {
        return ResourceBundle.getBundle("com.sh3d.mcp.plugin.McpPlugin", Locale.US);
    }

    private interface DialogWork {
        void run(McpSettingsDialog dialog, HttpMcpServer server, ResourceBundle bundle) throws Exception;
    }

    private void withDialog(ServerState state, List<String> warnings, DialogWork work) throws Exception {
        requireDisplay();
        onEdt(() -> {
            ResourceBundle bundle = bundle();
            HttpMcpServer server = server(state);
            McpSettingsDialog dialog = new McpSettingsDialog(null, server, bundle, warnings);
            try {
                work.run(dialog, server, bundle);
                return null;
            } finally {
                dialog.dispose();
            }
        });
    }

    @Test
    void universalComponentsAreAvailableByName() throws Exception {
        withDialog(ServerState.STOPPED, Collections.singletonList("Warning with a path"), (dialog, server, bundle) -> {
            assertFalse(named(dialog, "endpointField", JTextField.class).isEditable());
            assertInstanceOf(JButton.class, named(dialog, "copyUrlButton", JButton.class));
            assertInstanceOf(JComboBox.class, named(dialog, "clientComboBox", JComboBox.class));
            assertFalse(named(dialog, "configArea", JTextArea.class).isEditable());
            assertInstanceOf(JButton.class, named(dialog, "copyConfigButton", JButton.class));
            assertInstanceOf(JLabel.class, named(dialog, "configHintLabel", JLabel.class));
            assertInstanceOf(JLabel.class, named(dialog, "statusLabel", JLabel.class));
            JLabel warning = named(dialog, "tokenWarningLabel", JLabel.class);
            assertEquals(Color.RED, warning.getForeground());
        });
    }

    @Test
    void endpointAndConfigurationFollowValidAndInvalidPortInput() throws Exception {
        withDialog(ServerState.STOPPED, Collections.emptyList(), (dialog, server, bundle) -> {
            JTextField endpoint = named(dialog, "endpointField", JTextField.class);
            JTextArea config = named(dialog, "configArea", JTextArea.class);
            JTextField port = portField(dialog);
            assertEquals("http://127.0.0.1:9877/mcp", endpoint.getText());
            assertTrue(config.getText().contains("http://127.0.0.1:9877/mcp"));

            port.setText("8080");
            assertEquals("http://127.0.0.1:8080/mcp", endpoint.getText());
            assertTrue(config.getText().contains("http://127.0.0.1:8080/mcp"));

            port.setText("abc");
            assertEquals("http://127.0.0.1:9877/mcp", endpoint.getText());
            assertTrue(config.getText().contains("http://127.0.0.1:9877/mcp"));
        });
    }

    @Test
    void everyClientSelectionRefreshesConfigurationAndHint() throws Exception {
        withDialog(ServerState.STOPPED, Collections.emptyList(), (dialog, server, bundle) -> {
            JComboBox<?> combo = named(dialog, "clientComboBox", JComboBox.class);
            JTextArea config = named(dialog, "configArea", JTextArea.class);
            JLabel hint = named(dialog, "configHintLabel", JLabel.class);
            assertEquals(Arrays.asList(ClientPreset.values()), Arrays.asList(items(combo)));
            assertEquals(ClientPreset.GENERIC_HTTP, combo.getSelectedItem());
            for (ClientPreset preset : ClientPreset.values()) {
                combo.setSelectedItem(preset);
                assertEquals(McpClientConfigGenerator.generate(preset, 9877, false), config.getText(), preset.toString());
                assertEquals(MessageFormat.format(bundle.getString("dialog.config.hint"), preset.getConfigFileHint()),
                    hint.getText(), preset.toString());
            }
        });
    }

    @Test
    void configHintLabelRemainsVisibleWithoutClippingInRussianLocale() throws Exception {
        requireDisplay();
        onEdt(() -> {
            ResourceBundle russian = ResourceBundle.getBundle("com.sh3d.mcp.plugin.McpPlugin", new Locale("ru"));
            McpSettingsDialog dialog = new McpSettingsDialog(null, server(ServerState.STOPPED), russian);
            try {
                dialog.pack();
                dialog.validate();
                dialog.doLayout();
                named(dialog, "clientComboBox", JComboBox.class).setSelectedItem(ClientPreset.STDIO_BRIDGE);
                dialog.validate();
                dialog.doLayout();

                JLabel hint = named(dialog, "configHintLabel", JLabel.class);
                Container parent = hint.getParent();
                assertNotNull(parent);
                Rectangle bounds = hint.getBounds();
                assertTrue(bounds.width > 0, bounds.toString());
                assertTrue(bounds.height > 0, bounds.toString());
                assertTrue(bounds.x >= 0, bounds.toString());
                assertTrue(bounds.y >= 0, bounds.toString());
                assertTrue(bounds.y + bounds.height <= parent.getHeight(),
                    bounds + " exceeds parent " + parent.getSize());
                assertTrue(bounds.x + bounds.width <= parent.getWidth(),
                    bounds + " exceeds parent " + parent.getSize());
            } finally {
                dialog.dispose();
            }
            return null;
        });
    }

    private static Object[] items(JComboBox<?> combo) {
        Object[] items = new Object[combo.getModel().getSize()];
        for (int i = 0; i < items.length; i++) {
            items[i] = combo.getModel().getElementAt(i);
        }
        return items;
    }

    @Test
    void tokenModeCheckboxRefreshesTheSelectedClientConfiguration() throws Exception {
        requireDisplay();
        onEdt(() -> {
            AtomicBoolean requireToken = new AtomicBoolean(false);
            HttpMcpServer server = mock(HttpMcpServer.class);
            when(server.getPort()).thenReturn(9877);
            when(server.getState()).thenReturn(ServerState.STOPPED);
            when(server.isRequireToken()).thenAnswer(invocation -> requireToken.get());
            doAnswer(invocation -> {
                requireToken.set(invocation.getArgument(0));
                return null;
            }).when(server).setRequireToken(anyBoolean());
            ResourceBundle bundle = bundle();
            McpSettingsDialog dialog = new McpSettingsDialog(null, server, bundle);
            try (MockedStatic<JOptionPane> panes = mockStatic(JOptionPane.class)) {
                JComboBox<?> combo = named(dialog, "clientComboBox", JComboBox.class);
                combo.setSelectedItem(ClientPreset.CLAUDE_CODE);
                JTextArea config = named(dialog, "configArea", JTextArea.class);
                String before = config.getText();
                JCheckBox checkbox = tokenCheckBox(dialog, bundle);
                checkbox.doClick();
                assertTrue(requireToken.get());
                assertTrue(server.isRequireToken());
                assertEquals(McpClientConfigGenerator.generate(ClientPreset.CLAUDE_CODE, 9877, true), config.getText());
                assertNotEquals(before, config.getText());
                assertTrue(config.getText().contains("headersHelper"));
            } finally {
                dialog.dispose();
            }
            return null;
        });
    }

    @Test
    void copyButtonsDoNotConfigureExternalClientsOrWriteFiles() throws Exception {
        requireDisplay();
        onEdt(() -> {
            List<String> before = regularFiles();
            ResourceBundle bundle = bundle();
            HttpMcpServer server = server(ServerState.STOPPED);
            McpSettingsDialog dialog = new McpSettingsDialog(null, server, bundle);
            try (MockedStatic<JOptionPane> panes = mockStatic(JOptionPane.class)) {
                for (Component component : descendants(dialog)) {
                    if (component instanceof AbstractButton) {
                        AbstractButton button = (AbstractButton) component;
                        assertNotEquals("configureButton", button.getName());
                        String text = button.getText() == null ? "" : button.getText().toLowerCase(Locale.ROOT);
                        assertFalse(text.contains("claude"), "vendor-specific button: " + button.getText());
                        assertFalse(text.contains("auto-configure"), "auto-configuration button: " + button.getText());
                    }
                }
                named(dialog, "copyUrlButton", JButton.class).doClick();
                named(dialog, "copyConfigButton", JButton.class).doClick();
                assertEquals(before, regularFiles());
                assertTrue(regularFiles().isEmpty(), "copy actions must not create files in the temporary home");
            } finally {
                dialog.dispose();
            }
            return null;
        });
    }

    private List<String> regularFiles() throws IOException {
        if (!Files.exists(home)) {
            return Collections.emptyList();
        }
        List<String> files = new ArrayList<>();
        try (Stream<Path> paths = Files.walk(home)) {
            paths.filter(Files::isRegularFile).forEach(path -> files.add(home.relativize(path).toString()));
        }
        Collections.sort(files);
        return files;
    }

    @Test
    void runningStatusFormatsPortWithoutThousandsSeparator() throws Exception {
        withDialog(ServerState.RUNNING, Collections.emptyList(), (dialog, server, bundle) -> {
            String status = named(dialog, "statusLabel", JLabel.class).getText();
            assertTrue(status.contains("9877"), status);
            assertFalse(status.contains("9,877"), status);
        });
    }

    @Test
    void runningTransitionSyncsPortEndpointAndConfigFromServer() throws Exception {
        requireDisplay();
        HttpMcpServer server = server(ServerState.STOPPED);
        ArgumentCaptor<ServerStateListener> listener = ArgumentCaptor.forClass(ServerStateListener.class);
        McpSettingsDialog dialog = onEdt(() -> {
            McpSettingsDialog created = new McpSettingsDialog(null, server, bundle());
            verify(server).addStateListener(listener.capture());
            return created;
        });
        JTextField port = onEdt(() -> portField(dialog));
        try {
            onEdt(() -> {
                when(server.getPort()).thenReturn(8080);
                listener.getValue().onStateChanged(ServerState.STOPPED, ServerState.RUNNING);
                return null;
            });
            onEdt(() -> {
                assertTrue(named(dialog, "statusLabel", JLabel.class).getText().contains("8080"));
                assertEquals("8080", port.getText());
                assertEquals("http://127.0.0.1:8080/mcp",
                    named(dialog, "endpointField", JTextField.class).getText());
                String config = named(dialog, "configArea", JTextArea.class).getText();
                assertTrue(config.contains("http://127.0.0.1:8080/mcp"), config);
                assertFalse(config.contains("9877"), config);
                return null;
            });
        } finally {
            onEdt(() -> {
                dialog.dispose();
                return null;
            });
        }
    }

    @Test
    void startFailureFormatsPortWithoutThousandsSeparator() throws Exception {
        requireDisplay();
        onEdt(() -> {
            AtomicReference<Object> message = new AtomicReference<>();
            ResourceBundle bundle = bundle();
            HttpMcpServer server = server(ServerState.STOPPED);
            when(server.getLastStartupError()).thenReturn(new IOException("boom"));
            McpSettingsDialog dialog = null;
            try (MockedStatic<JOptionPane> panes = mockStatic(JOptionPane.class)) {
                panes.when(() -> JOptionPane.showMessageDialog(any(Component.class), any(), anyString(), anyInt()))
                    .thenAnswer(invocation -> {
                        message.set(invocation.getArgument(1));
                        return null;
                    });
                dialog = new McpSettingsDialog(null, server, bundle);
                assertNotNull(message.get(), "startup error was not displayed");
                String text = String.valueOf(message.get());
                assertTrue(text.contains("9877"), text);
                assertFalse(text.contains("9,877"), text);
            } finally {
                if (dialog != null) {
                    dialog.dispose();
                }
            }
            return null;
        });
    }

    @Test
    void warningHtmlPreservesConsecutiveSpacesInPath() throws Exception {
        String path = "C:\\Users\\John  Doe\\sh3d-mcp.properties";
        withDialog(ServerState.STOPPED, Collections.singletonList("Cannot read '" + path + "'"), (dialog, server, bundle) -> {
            String html = named(dialog, "tokenWarningLabel", JLabel.class).getText();
            assertTrue(html.replace("&nbsp;", " ").contains(path), html);
            boolean nonBreakingSpaces = html.contains("John&nbsp;&nbsp;Doe")
                || html.contains("John&nbsp; Doe")
                || html.contains("John &nbsp;Doe");
            assertTrue(nonBreakingSpaces,
                "consecutive spaces must survive Swing HTML rendering: " + html);
        });
    }

    @Test
    void dialogHandlesMissingTokenPathGracefully() throws Exception {
        requireDisplay();
        onEdt(() -> {
            HttpMcpServer server = server(ServerState.STOPPED);
            when(server.isRequireToken()).thenReturn(true);
            ResourceBundle bundle = bundle();
            try (MockedStatic<PluginConfig> config = mockStatic(PluginConfig.class)) {
                config.when(PluginConfig::resolveTokenPath).thenReturn(null);
                McpSettingsDialog dialog = new McpSettingsDialog(null, server, bundle);
                try {
                    JComboBox<?> combo = named(dialog, "clientComboBox", JComboBox.class);
                    JTextArea configArea = named(dialog, "configArea", JTextArea.class);
                    JButton copyButton = named(dialog, "copyConfigButton", JButton.class);
                    for (ClientPreset preset : Arrays.asList(ClientPreset.CLAUDE_CODE, ClientPreset.STDIO_BRIDGE)) {
                        combo.setSelectedItem(preset);
                        assertFalse(configArea.getText().trim().isEmpty(), preset.toString());
                        assertFalse(copyButton.isEnabled(), preset.toString());
                    }
                    combo.setSelectedItem(ClientPreset.GENERIC_HTTP);
                    assertTrue(copyButton.isEnabled());
                } finally {
                    dialog.dispose();
                }
            }
            return null;
        });
    }

    static Stream<String> allBundleResources() {
        return Stream.concat(Stream.of(BASE_RESOURCE), Arrays.stream(LOCALE_SUFFIXES)
            .map(suffix -> "/com/sh3d/mcp/plugin/McpPlugin" + suffix + ".properties"));
    }

    private static Properties loadProperties(String resource) throws IOException {
        Properties properties = new Properties();
        try (InputStream input = McpSettingsDialogUniversalSpecTest.class.getResourceAsStream(resource)) {
            assertNotNull(input, "missing " + resource);
            properties.load(input);
        }
        return properties;
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("allBundleResources")
    void bundleContainsNoVendorName(String resource) throws IOException {
        try (InputStream input = McpSettingsDialogUniversalSpecTest.class.getResourceAsStream(resource)) {
            assertNotNull(input, "missing " + resource);
            String content = new String(input.readAllBytes(), StandardCharsets.ISO_8859_1);
            assertFalse(content.toLowerCase(Locale.ROOT).contains("claude"), resource);
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("allBundleResources")
    void configHintExistsAndFormatsInEveryBundle(String resource) throws IOException {
        String hint = loadProperties(resource).getProperty("dialog.config.hint");
        assertNotNull(hint, resource + " is missing dialog.config.hint");
        assertTrue(hint.contains("{0}"), resource + ": " + hint);
        MessageFormat format = assertDoesNotThrow(() -> new MessageFormat(hint), resource);
        assertTrue(format.format(new Object[] {"client-config.json"}).contains("client-config.json"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("allBundleResources")
    void removedAutoConfigurationKeysAreAbsent(String resource) throws IOException {
        Properties properties = loadProperties(resource);
        for (String key : REMOVED_KEYS) {
            assertFalse(properties.containsKey(key), resource + " still contains " + key);
        }
    }
}
