package com.sh3d.mcp.plugin;

import com.sh3d.mcp.config.AuthTokenStore;
import com.sh3d.mcp.config.McpClientConfigGenerator;
import com.sh3d.mcp.config.PluginConfig;
import com.sh3d.mcp.http.HttpMcpServer;
import com.sh3d.mcp.server.ServerState;

import javax.swing.*;
import javax.swing.border.TitledBorder;
import java.awt.*;
import java.awt.datatransfer.StringSelection;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.text.MessageFormat;
import java.util.Collections;
import java.util.List;
import java.util.Properties;
import java.util.ResourceBundle;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Диалог настроек MCP-сервера: управление сервером и конфигурация клиентов MCP.
 */
public class McpSettingsDialog extends JDialog {

    private static final Logger LOG = Logger.getLogger(McpSettingsDialog.class.getName());

    static final String REPO_URL = "https://github.com/grimashevich/sweethome3d-mcp-server";
    private static final String GITHUB_API_URL =
            "https://api.github.com/repos/grimashevich/sweethome3d-mcp-server/releases/latest";

    private final HttpMcpServer httpServer;
    private final ResourceBundle bundle;
    private final String pluginVersion;

    private JLabel statusLabel;
    private JLabel versionLabel;
    private JButton checkUpdatesButton;
    private JTextField portField;
    private JButton toggleButton;
    private JTextField endpointField;
    private JButton copyUrlButton;
    private JComboBox<McpClientConfigGenerator.ClientPreset> clientComboBox;
    private JTextArea configArea;
    private JButton copyConfigButton;
    private JLabel configHintLabel;
    private JPasswordField tokenField;
    private JButton copyTokenButton;
    private JButton rotateTokenButton;
    private JCheckBox requireTokenCheckBox;
    private JLabel tokenLabel;
    private JLabel tokenWarningLabel;

    public McpSettingsDialog(Frame owner, HttpMcpServer httpServer, ResourceBundle bundle) {
        this(owner, httpServer, bundle, Collections.emptyList());
    }

    public McpSettingsDialog(Frame owner, HttpMcpServer httpServer, ResourceBundle bundle,
                             List<String> configWarnings) {
        super(owner, bundle.getString("dialog.title"), false);
        this.httpServer = httpServer;
        this.bundle = bundle;
        this.pluginVersion = readPluginVersion();

        initComponents();
        if (!configWarnings.isEmpty()) {
            // Переносим длинные сообщения, экранируя данные конфигурации для HTML-метки.
            StringBuilder text = new StringBuilder("<html><body style='width: 420px'>");
            text.append(escapeHtml(bundle.getString("dialog.token.configWarning")));
            for (String warning : configWarnings) {
                text.append("<br>").append(escapeHtml(warning));
            }
            text.append("</body></html>");
            tokenWarningLabel = new JLabel(text.toString());
            tokenWarningLabel.setName("tokenWarningLabel");
            tokenWarningLabel.setForeground(Color.RED);
        }
        layoutComponents();
        updateState(httpServer.getState());

        httpServer.addStateListener((oldState, newState) ->
                SwingUtilities.invokeLater(() -> updateState(newState)));

        addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(WindowEvent e) {
                setVisible(false);
            }
        });

        setDefaultCloseOperation(HIDE_ON_CLOSE);
        pack();
        setMinimumSize(getPreferredSize());
        setLocationRelativeTo(owner);
    }

    private static String escapeHtml(String text) {
        String escaped = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
        StringBuilder out = new StringBuilder(escaped.length());
        for (int index = 0; index < escaped.length(); ) {
            if (escaped.charAt(index) != ' ') {
                out.append(escaped.charAt(index++));
                continue;
            }
            int end = index;
            while (end < escaped.length() && escaped.charAt(end) == ' ') {
                end++;
            }
            if (end - index == 1) {
                out.append(' ');
            } else {
                for (int space = index; space < end; space++) {
                    out.append("&nbsp;");
                }
            }
            index = end;
        }
        return out.toString();
    }

    private void initComponents() {
        statusLabel = new JLabel();
        statusLabel.setName("statusLabel");
        statusLabel.setFont(statusLabel.getFont().deriveFont(Font.BOLD));

        versionLabel = new JLabel(MessageFormat.format(bundle.getString("dialog.version.text"), pluginVersion));
        versionLabel.setForeground(Color.GRAY);

        checkUpdatesButton = new JButton(bundle.getString("dialog.button.checkUpdates"));
        checkUpdatesButton.addActionListener(e -> onCheckForUpdates());

        portField = new JTextField(String.valueOf(httpServer.getPort()), 8);

        toggleButton = new JButton();
        toggleButton.addActionListener(e -> onToggle());

        endpointField = new JTextField(28);
        endpointField.setName("endpointField");
        endpointField.setEditable(false);
        endpointField.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));

        copyUrlButton = new JButton(bundle.getString("dialog.button.copyUrl"));
        copyUrlButton.setName("copyUrlButton");
        copyUrlButton.addActionListener(e -> onCopyUrl());

        clientComboBox = new JComboBox<>(McpClientConfigGenerator.ClientPreset.values());
        clientComboBox.setName("clientComboBox");
        clientComboBox.setSelectedItem(McpClientConfigGenerator.ClientPreset.GENERIC_HTTP);

        configArea = new JTextArea(8, 42);
        configArea.setName("configArea");
        configArea.setEditable(false);
        configArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        installContextMenu(configArea);

        copyConfigButton = new JButton(bundle.getString("dialog.button.copyClipboard"));
        copyConfigButton.setName("copyConfigButton");
        copyConfigButton.addActionListener(e -> onCopyConfig());

        configHintLabel = new JLabel();
        configHintLabel.setName("configHintLabel");

        portField.getDocument().addDocumentListener(new javax.swing.event.DocumentListener() {
            @Override public void insertUpdate(javax.swing.event.DocumentEvent e) { updateConfigArea(); }
            @Override public void removeUpdate(javax.swing.event.DocumentEvent e) { updateConfigArea(); }
            @Override public void changedUpdate(javax.swing.event.DocumentEvent e) { updateConfigArea(); }
        });
        clientComboBox.addActionListener(e -> updateConfigArea());
        updateConfigArea();

        tokenField = new JPasswordField(20);
        tokenField.setEditable(false);
        copyTokenButton = new JButton(bundle.getString("dialog.button.copyToken"));
        copyTokenButton.addActionListener(e -> onCopyToken());
        rotateTokenButton = new JButton(bundle.getString("dialog.button.rotateToken"));
        rotateTokenButton.addActionListener(e -> onRotateToken());
        requireTokenCheckBox = new JCheckBox(bundle.getString("dialog.token.require"), httpServer.isRequireToken());
        requireTokenCheckBox.setEnabled(System.getProperty(PluginConfig.REQUIRE_TOKEN_PROPERTY) == null);
        requireTokenCheckBox.addActionListener(e -> onRequireTokenChanged());
        tokenLabel = new JLabel(bundle.getString("dialog.token.label"));
        updateTokenField();
    }

    private void layoutComponents() {
        JPanel content = new JPanel(new BorderLayout(0, 10));
        content.setBorder(BorderFactory.createEmptyBorder(12, 12, 12, 12));

        // --- Server panel ---
        JPanel serverPanel = new JPanel(new GridBagLayout());
        serverPanel.setBorder(BorderFactory.createTitledBorder(
                BorderFactory.createEtchedBorder(), bundle.getString("dialog.server.border"),
                TitledBorder.LEFT, TitledBorder.TOP));

        GridBagConstraints gbc = new GridBagConstraints();
        gbc.insets = new Insets(4, 6, 4, 6);
        gbc.anchor = GridBagConstraints.WEST;

        // Status row
        gbc.gridx = 0; gbc.gridy = 0;
        serverPanel.add(new JLabel(bundle.getString("dialog.status.label")), gbc);
        gbc.gridx = 1; gbc.gridwidth = 2; gbc.fill = GridBagConstraints.HORIZONTAL;
        serverPanel.add(statusLabel, gbc);

        // Version row
        gbc.gridx = 0; gbc.gridy = 1; gbc.gridwidth = 1; gbc.fill = GridBagConstraints.NONE;
        serverPanel.add(new JLabel(bundle.getString("dialog.version.label")), gbc);
        gbc.gridx = 1;
        serverPanel.add(versionLabel, gbc);
        gbc.gridx = 2;
        serverPanel.add(checkUpdatesButton, gbc);

        // Port row
        gbc.gridx = 0; gbc.gridy = 2; gbc.gridwidth = 1; gbc.fill = GridBagConstraints.NONE;
        serverPanel.add(new JLabel(bundle.getString("dialog.port.label")), gbc);
        gbc.gridx = 1;
        serverPanel.add(portField, gbc);
        gbc.gridx = 2;
        serverPanel.add(toggleButton, gbc);

        // Token mode
        gbc.gridx = 0; gbc.gridy = 3; gbc.gridwidth = 1; gbc.fill = GridBagConstraints.NONE;
        gbc.gridwidth = 3;
        serverPanel.add(requireTokenCheckBox, gbc);

        // Предупреждение рядом с настройкой режима токена.
        gbc.gridx = 0; gbc.gridy = 4; gbc.gridwidth = 1;
        if (tokenWarningLabel != null) {
            gbc.gridwidth = 3;
            gbc.fill = GridBagConstraints.HORIZONTAL;
            serverPanel.add(tokenWarningLabel, gbc);
        }

        // Token row
        gbc.gridx = 0; gbc.gridy = 5; gbc.gridwidth = 1; gbc.fill = GridBagConstraints.NONE;
        serverPanel.add(tokenLabel, gbc);
        gbc.gridx = 1;
        serverPanel.add(tokenField, gbc);
        gbc.gridx = 2;
        JPanel tokenButtons = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        tokenButtons.add(copyTokenButton);
        tokenButtons.add(rotateTokenButton);
        serverPanel.add(tokenButtons, gbc);

        content.add(serverPanel, BorderLayout.NORTH);

        JPanel configPanel = new JPanel(new BorderLayout(0, 6));
        configPanel.setBorder(BorderFactory.createTitledBorder(
                BorderFactory.createEtchedBorder(), bundle.getString("dialog.config.border"),
                TitledBorder.LEFT, TitledBorder.TOP));

        JPanel selectors = new JPanel(new GridBagLayout());
        GridBagConstraints row = new GridBagConstraints();
        row.insets = new Insets(2, 4, 2, 4);
        row.anchor = GridBagConstraints.WEST;
        row.gridx = 0; row.gridy = 0;
        selectors.add(new JLabel(bundle.getString("dialog.endpoint.label")), row);
        row.gridx = 1; row.fill = GridBagConstraints.HORIZONTAL; row.weightx = 1;
        selectors.add(endpointField, row);
        row.gridx = 2; row.fill = GridBagConstraints.NONE; row.weightx = 0;
        selectors.add(copyUrlButton, row);
        row.gridx = 0; row.gridy = 1; row.gridwidth = 1;
        selectors.add(new JLabel(bundle.getString("dialog.client.label")), row);
        row.gridx = 1; row.gridwidth = 2; row.fill = GridBagConstraints.HORIZONTAL; row.weightx = 1;
        selectors.add(clientComboBox, row);
        configPanel.add(selectors, BorderLayout.NORTH);

        JScrollPane scrollPane = new JScrollPane(configArea);
        scrollPane.setVerticalScrollBarPolicy(ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED);
        configPanel.add(scrollPane, BorderLayout.CENTER);

        JPanel configButtons = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 0));
        configButtons.add(copyConfigButton);
        JPanel configBottom = new JPanel(new BorderLayout(0, 4));
        configBottom.add(configButtons, BorderLayout.NORTH);
        configBottom.add(configHintLabel, BorderLayout.SOUTH);
        configPanel.add(configBottom, BorderLayout.SOUTH);
        content.add(configPanel, BorderLayout.CENTER);

        // --- Bottom panel: GitHub link (left) + Close (right) ---
        JPanel bottomPanel = new JPanel(new BorderLayout());
        JLabel repoLink = createLinkLabel(bundle.getString("dialog.link.github"), REPO_URL);
        repoLink.setFont(repoLink.getFont().deriveFont(11f));
        bottomPanel.add(repoLink, BorderLayout.WEST);

        JButton closeButton = new JButton(bundle.getString("dialog.button.close"));
        closeButton.addActionListener(e -> setVisible(false));
        JPanel closeWrap = new JPanel(new FlowLayout(FlowLayout.RIGHT, 0, 0));
        closeWrap.add(closeButton);
        bottomPanel.add(closeWrap, BorderLayout.EAST);

        content.add(bottomPanel, BorderLayout.SOUTH);

        setContentPane(content);
    }

    private void updateState(ServerState state) {
        switch (state) {
            case RUNNING:
                String runningPort = String.valueOf(httpServer.getPort());
                statusLabel.setText(MessageFormat.format(bundle.getString("dialog.status.running"),
                        runningPort));
                statusLabel.setForeground(new Color(0, 128, 0));
                toggleButton.setText(bundle.getString("dialog.button.stop"));
                toggleButton.setEnabled(true);
                portField.setEnabled(false);
                if (!runningPort.equals(portField.getText().trim())) {
                    portField.setText(runningPort);
                }
                updateTokenField();
                updateConfigArea();
                break;
            case STOPPED:
                statusLabel.setText(bundle.getString("dialog.status.stopped"));
                statusLabel.setForeground(Color.GRAY);
                toggleButton.setText(bundle.getString("dialog.button.start"));
                toggleButton.setEnabled(true);
                portField.setEnabled(true);
                // Показать ошибку при неудачном старте
                Exception error = httpServer.getLastStartupError();
                if (error != null) {
                    showError(MessageFormat.format(bundle.getString("dialog.error.startFailed"),
                            String.valueOf(httpServer.getPort()), error.getMessage()));
                }
                break;
            case STARTING:
                statusLabel.setText(bundle.getString("dialog.status.starting"));
                statusLabel.setForeground(new Color(200, 150, 0));
                toggleButton.setEnabled(false);
                portField.setEnabled(false);
                break;
            case STOPPING:
                statusLabel.setText(bundle.getString("dialog.status.stopping"));
                statusLabel.setForeground(new Color(200, 150, 0));
                toggleButton.setEnabled(false);
                portField.setEnabled(false);
                break;
        }
    }

    private void onToggle() {
        if (httpServer.getState() == ServerState.STOPPED) {
            int port = parsePort();
            if (port < 0) return;

            if (port != httpServer.getPort()) {
                httpServer.setPort(port);
            }
            httpServer.start();
        } else {
            httpServer.stop();
        }
    }

    private void onCheckForUpdates() {
        checkUpdatesButton.setEnabled(false);
        checkUpdatesButton.setText(bundle.getString("dialog.button.checking"));

        Thread t = new Thread(() -> {
            String latest = fetchLatestVersion();
            SwingUtilities.invokeLater(() -> {
                checkUpdatesButton.setEnabled(true);
                checkUpdatesButton.setText(bundle.getString("dialog.button.checkUpdates"));

                if (latest == null) {
                    JOptionPane.showMessageDialog(this,
                            bundle.getString("dialog.update.failed.message"),
                            bundle.getString("dialog.update.failed.title"), JOptionPane.WARNING_MESSAGE);
                } else if (isNewerVersion(latest, pluginVersion)) {
                    int choice = JOptionPane.showConfirmDialog(this,
                            MessageFormat.format(bundle.getString("dialog.update.available.message"), latest, pluginVersion),
                            bundle.getString("dialog.update.available.title"),
                            JOptionPane.YES_NO_OPTION,
                            JOptionPane.INFORMATION_MESSAGE);
                    if (choice == JOptionPane.YES_OPTION) {
                        openUrl(REPO_URL + "/releases/tag/v" + latest);
                    }
                } else {
                    JOptionPane.showMessageDialog(this,
                            MessageFormat.format(bundle.getString("dialog.update.upToDate.message"), pluginVersion),
                            bundle.getString("dialog.update.upToDate.title"), JOptionPane.INFORMATION_MESSAGE);
                }
            });
        }, "mcp-update-check");
        t.setDaemon(true);
        t.start();
    }

    private String fetchLatestVersion() {
        try {
            URL url = new URL(GITHUB_API_URL);
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setRequestProperty("Accept", "application/vnd.github+json");
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(5000);
            if (conn.getResponseCode() != 200) return null;

            StringBuilder sb = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(conn.getInputStream()))) {
                String line;
                while ((line = reader.readLine()) != null) sb.append(line);
            }

            // Extract "tag_name" value without external JSON library
            String json = sb.toString();
            int idx = json.indexOf("\"tag_name\"");
            if (idx < 0) return null;
            int colon = json.indexOf(':', idx);
            int start = json.indexOf('"', colon) + 1;
            int end = json.indexOf('"', start);
            if (start <= 0 || end <= start) return null;
            String tag = json.substring(start, end);
            return tag.startsWith("v") ? tag.substring(1) : tag;
        } catch (Exception e) {
            LOG.log(Level.FINE, "Update check failed", e);
            return null;
        }
    }

    private boolean isNewerVersion(String latest, String current) {
        try {
            String[] l = latest.split("\\.");
            String[] c = current.split("\\.");
            int len = Math.max(l.length, c.length);
            for (int i = 0; i < len; i++) {
                int lv = i < l.length ? Integer.parseInt(l[i].trim()) : 0;
                int cv = i < c.length ? Integer.parseInt(c[i].trim()) : 0;
                if (lv > cv) return true;
                if (lv < cv) return false;
            }
            return false;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private JLabel createLinkLabel(String text, String url) {
        JLabel label = new JLabel("<html><a href=''>" + text + "</a></html>");
        label.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        label.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent e) {
                openUrl(url);
            }
        });
        return label;
    }

    private void openUrl(String url) {
        try {
            Desktop.getDesktop().browse(new URI(url));
        } catch (Exception e) {
            LOG.log(Level.WARNING, "Could not open URL: " + url, e);
        }
    }

    private int parsePort() {
        String text = portField.getText().trim();
        try {
            int port = Integer.parseInt(text);
            if (port < 1 || port > 65535) {
                showError(bundle.getString("dialog.error.portRange"));
                return -1;
            }
            return port;
        } catch (NumberFormatException e) {
            showError(MessageFormat.format(bundle.getString("dialog.error.portInvalid"), text));
            return -1;
        }
    }

    private int getDisplayPort() {
        String text = portField.getText().trim();
        try {
            int port = Integer.parseInt(text);
            if (port >= 1 && port <= 65535) return port;
        } catch (NumberFormatException ignored) {
        }
        return httpServer.getPort();
    }

    private void updateConfigArea() {
        int port = getDisplayPort();
        McpClientConfigGenerator.ClientPreset preset =
                (McpClientConfigGenerator.ClientPreset) clientComboBox.getSelectedItem();
        if (preset == null) {
            preset = McpClientConfigGenerator.ClientPreset.GENERIC_HTTP;
        }
        endpointField.setText(McpClientConfigGenerator.endpointUrl(port));
        try {
            configArea.setText(McpClientConfigGenerator.generate(preset, port, httpServer.isRequireToken()));
            copyConfigButton.setEnabled(true);
        } catch (IllegalStateException | IllegalArgumentException ex) {
            String message = ex.getMessage();
            configArea.setText(message == null || message.isEmpty() ? ex.toString() : message);
            copyConfigButton.setEnabled(false);
        }
        configArea.setCaretPosition(0);
        configHintLabel.setText(MessageFormat.format(
                bundle.getString("dialog.config.hint"), preset.getConfigFileHint()));
    }

    private void onCopyUrl() {
        copyToClipboard(endpointField.getText(), "dialog.clipboard.urlCopied");
    }

    private void onCopyConfig() {
        copyToClipboard(configArea.getText(), "dialog.clipboard.message");
    }

    private void copyToClipboard(String text, String messageKey) {
        Toolkit.getDefaultToolkit().getSystemClipboard()
                .setContents(new StringSelection(text), null);
        JOptionPane.showMessageDialog(this, bundle.getString(messageKey),
                bundle.getString("dialog.clipboard.title"), JOptionPane.INFORMATION_MESSAGE);
    }

    private void updateTokenField() {
        AuthTokenStore store = httpServer.getTokenStore();
        boolean enabled = httpServer.isRequireToken();
        requireTokenCheckBox.setSelected(enabled);
        tokenLabel.setEnabled(enabled);
        tokenField.setEnabled(enabled);
        tokenField.setText(enabled && store != null ? store.current() : "");
        copyTokenButton.setEnabled(enabled && store != null);
        rotateTokenButton.setEnabled(enabled && store != null);
    }

    private void onRequireTokenChanged() {
        boolean previous = httpServer.isRequireToken();
        try {
            httpServer.setRequireToken(requireTokenCheckBox.isSelected());
            PluginConfig.saveRequireToken(httpServer.isRequireToken());
            if (tokenWarningLabel != null) {
                tokenWarningLabel.setVisible(false);
            }
        } catch (IOException ex) {
            try {
                httpServer.setRequireToken(previous);
            } catch (IOException rollbackError) {
                ex.addSuppressed(rollbackError);
            }
            LOG.log(Level.WARNING, "Could not change token requirement", ex);
            showError(MessageFormat.format(bundle.getString("dialog.token.require.error"), ex.getMessage()));
        }
        updateTokenField();
        updateConfigArea();
    }

    private void onCopyToken() {
        AuthTokenStore store = httpServer.getTokenStore();
        if (!httpServer.isRequireToken() || store == null) return;
        Toolkit.getDefaultToolkit().getSystemClipboard()
                .setContents(new StringSelection(store.current()), null);
        JOptionPane.showMessageDialog(this, bundle.getString("dialog.token.copied.message"),
                bundle.getString("dialog.clipboard.title"), JOptionPane.INFORMATION_MESSAGE);
    }

    private void onRotateToken() {
        AuthTokenStore store = httpServer.getTokenStore();
        if (!httpServer.isRequireToken() || store == null) return;
        int choice = JOptionPane.showConfirmDialog(this,
                bundle.getString("dialog.token.rotate.confirm"),
                bundle.getString("dialog.token.rotate.title"),
                JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE);
        if (choice != JOptionPane.OK_OPTION) return;
        try {
            store.rotate();
            updateTokenField();
        } catch (IOException ex) {
            LOG.log(Level.WARNING, "Token rotation failed", ex);
            showError(MessageFormat.format(bundle.getString("dialog.token.rotate.error"), ex.getMessage()));
        }
    }

    private void showError(String message) {
        JOptionPane.showMessageDialog(this, message,
                bundle.getString("dialog.error.title"), JOptionPane.ERROR_MESSAGE);
    }

    private void installContextMenu(JTextArea area) {
        JPopupMenu menu = new JPopupMenu();
        JMenuItem copyItem = new JMenuItem(bundle.getString("dialog.context.copy"));
        copyItem.addActionListener(e -> area.copy());
        JMenuItem selectAllItem = new JMenuItem(bundle.getString("dialog.context.selectAll"));
        selectAllItem.addActionListener(e -> area.selectAll());
        menu.add(copyItem);
        menu.addSeparator();
        menu.add(selectAllItem);
        area.addMouseListener(new MouseAdapter() {
            @Override public void mousePressed(MouseEvent e)  { maybeShow(e); }
            @Override public void mouseReleased(MouseEvent e) { maybeShow(e); }
            private void maybeShow(MouseEvent e) {
                if (e.isPopupTrigger()) {
                    copyItem.setEnabled(area.getSelectedText() != null);
                    menu.show(area, e.getX(), e.getY());
                }
            }
        });
    }

    private static String readPluginVersion() {
        try (InputStream in = McpSettingsDialog.class
                .getResourceAsStream("/ApplicationPlugin.properties")) {
            if (in == null) return "unknown";
            Properties props = new Properties();
            props.load(in);
            return props.getProperty("version", "unknown");
        } catch (IOException e) {
            return "unknown";
        }
    }
}
