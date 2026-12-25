package com.sh3d.mcp.plugin;

import com.eteks.sweethome3d.model.Home;
import com.eteks.sweethome3d.plugin.Plugin;
import com.sh3d.mcp.SpecLogLines;
import com.sh3d.mcp.config.PluginConfig;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Файловый журнал плагина {@code sh3d-mcp.log} (его ставит сам плагин при запуске) хранит каждое сообщение записи
 * в одной строке: управляющие символы, U+2028 и U+2029 из текста сообщения экранированы вида «обратная косая, u,
 * четыре шестнадцатеричные цифры», обратная косая остаётся как есть (пути Windows читаемы). Подделать запись
 * журнала текстом сообщения нельзя — ни прямой записью, ни через команду, ни через настройку.
 * Плагин запускается как в Sweet Home 3D, через {@code getActions()}, с каталогом плагинов во временном домашнем
 * каталоге.
 */
class PluginLogFileSpecTest {

    private static final String MARKER = SpecLogLines.MARKER;

    @TempDir
    Path home;

    // ==================== Запуск плагина ====================

    /** Что сделать, пока плагин работает; получает порт сервера MCP. */
    private interface WhileRunning {
        void run(int port) throws Exception;
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static String readPluginLog(Path pluginsDir) throws IOException {
        StringBuilder text = new StringBuilder();
        try (Stream<Path> files = Files.list(pluginsDir)) {
            for (Path p : (Iterable<Path>) files::iterator) {
                String name = p.getFileName().toString();
                if (name.startsWith("sh3d-mcp.log") && !name.endsWith(".lck")) {
                    text.append(new String(Files.readAllBytes(p), StandardCharsets.UTF_8));
                }
            }
        }
        return text.toString();
    }

    /** Сцена плагина, как её передаёт Sweet Home 3D (сеттер пакетный — так его зовёт менеджер плагинов). */
    private static void giveHome(SH3DMcpPlugin plugin, Home sceneHome) throws Exception {
        Method setHome = Plugin.class.getDeclaredMethod("setHome", Home.class);
        setHome.setAccessible(true);
        setHome.invoke(plugin, sceneHome);
    }

    /**
     * Запускает плагин с домашним каталогом {@code userHome} и системными свойствами {@code properties}, выполняет
     * {@code whileRunning}, останавливает плагин и возвращает текст его файла журнала.
     */
    private static String runPlugin(Path userHome, Map<String, String> properties, Home sceneHome,
                                    WhileRunning whileRunning) throws Exception {
        assumeTrue(System.getenv("APPDATA") == null || System.getenv("APPDATA").isEmpty(),
                "APPDATA is set; cannot redirect the plugins folder by user.home");
        Map<String, String> settings = new LinkedHashMap<>();
        settings.put("sh3d.mcp.autoStart", "false");
        settings.put("sh3d.mcp.port", String.valueOf(freePort()));
        settings.putAll(properties);
        Map<String, String> saved = new LinkedHashMap<>();
        saved.put("user.home", System.getProperty("user.home"));
        saved.put(PluginConfig.REQUIRE_TOKEN_PROPERTY, System.getProperty(PluginConfig.REQUIRE_TOKEN_PROPERTY));
        saved.put("sh3d.mcp.logLevel", System.getProperty("sh3d.mcp.logLevel"));
        for (String key : settings.keySet()) {
            saved.put(key, System.getProperty(key));
        }
        Logger pluginLogger = Logger.getLogger("com.sh3d.mcp");
        Level savedLevel = pluginLogger.getLevel();
        try {
            System.setProperty("user.home", userHome.toString());
            System.clearProperty(PluginConfig.REQUIRE_TOKEN_PROPERTY);
            System.clearProperty("sh3d.mcp.logLevel");
            Path log = PluginConfig.resolveLogPath();
            assumeTrue(log != null && log.startsWith(userHome), "log path not redirected into the temp home");
            // каталог плагинов существует: в нём установлен сам плагин
            Files.createDirectories(log.getParent());
            for (Map.Entry<String, String> e : settings.entrySet()) {
                System.setProperty(e.getKey(), e.getValue());
            }

            SH3DMcpPlugin plugin = new SH3DMcpPlugin();
            try {
                if (sceneHome != null) {
                    giveHome(plugin, sceneHome);
                }
                plugin.getActions();
                whileRunning.run(Integer.parseInt(settings.get("sh3d.mcp.port")));
            } finally {
                plugin.destroy();
            }
            return readPluginLog(log.getParent());
        } finally {
            pluginLogger.setLevel(savedLevel);
            for (Map.Entry<String, String> e : saved.entrySet()) {
                if (e.getValue() == null) {
                    System.clearProperty(e.getKey());
                } else {
                    System.setProperty(e.getKey(), e.getValue());
                }
            }
        }
    }

    // ==================== Проверка файла ====================

    /** Строки файла журнала (разделитель строк файла — LF или CRLF). */
    private static String[] lines(String text) {
        return text.split("\r?\n", -1);
    }

    /**
     * Сообщение {@code message} стоит в файле одной строкой: каждая строка файла с {@code anchor} или
     * {@code marker} содержит оба, в ней нет управляющих символов и разделителей строк, и снятием экранирования
     * из неё восстанавливается {@code message}.
     */
    private static void assertMessageOnOneLine(String text, String message, String anchor, String marker) {
        boolean recovered = false;
        int seen = 0;
        for (String line : lines(text)) {
            if (!line.contains(anchor) && !line.contains(marker)) {
                continue;
            }
            seen++;
            assertTrue(line.contains(anchor) && line.contains(marker),
                    "the message broke out of its line in sh3d-mcp.log: [" + SpecLogLines.visible(line) + "] of "
                            + SpecLogLines.visible(message) + "\n" + SpecLogLines.visible(text));
            SpecLogLines.assertNoLineBreak(line, SpecLogLines.visible(message));
            recovered |= SpecLogLines.unescape(line).contains(message);
        }
        assertTrue(seen > 0, "the message must reach sh3d-mcp.log: " + SpecLogLines.visible(message)
                + "\n" + SpecLogLines.visible(text));
        assertTrue(recovered, "the message must be recoverable by unescaping: " + SpecLogLines.visible(message)
                + "\n" + SpecLogLines.visible(text));
    }

    /** Сообщение с символом {@code c} между якорем и маркером; номер делает якорь и маркер уникальными. */
    private static String forgedMessage(int n, char c) {
        return String.format("spec-message-%02d before", n) + c + String.format("SEVERE: %s-%02d after", MARKER, n);
    }

    // ==================== (а) Форматтер файла журнала ====================

    // Любая запись журнала плагина: управляющий символ или разделитель строк в сообщении не начинает в файле новую
    // строку и не управляет терминалом; сообщение восстанавливается из строки.
    @Test
    void eachMessageStaysOnOneLineOfThePluginLogFile() throws Exception {
        List<String> messages = new ArrayList<>();
        for (int i = 0; i < SpecLogLines.INJECTED.length; i++) {
            messages.add(forgedMessage(i, SpecLogLines.INJECTED[i]));
        }
        messages.add(String.format("spec-message-%02d before", messages.size()) + "\r\nSEVERE: "
                + String.format("%s-%02d", MARKER, messages.size()) + " after");
        Logger logger = Logger.getLogger("com.sh3d.mcp.spec.LogFile");

        String text = runPlugin(home.resolve("messages"), new LinkedHashMap<>(), null, port -> {
            for (String message : messages) {
                logger.warning(message);
            }
        });

        List<Executable> checks = new ArrayList<>();
        for (int i = 0; i < messages.size(); i++) {
            String message = messages.get(i);
            String anchor = String.format("spec-message-%02d", i);
            String marker = String.format("%s-%02d", MARKER, i);
            checks.add(() -> assertMessageOnOneLine(text, message, anchor, marker));
        }
        assertAll(checks);
    }

    // Запись с исключением: сообщение записи всё так же не порождает новую запись; само исключение в файле есть
    // (его стек пишется штатными строками — формат стека здесь не задаётся).
    @Test
    void messageOfARecordWithAnExceptionStaysOnOneLine() throws Exception {
        String message = "spec-thrown before\nSEVERE: " + MARKER + " after";
        Logger logger = Logger.getLogger("com.sh3d.mcp.spec.LogFile");

        String text = runPlugin(home.resolve("thrown"), new LinkedHashMap<>(), null,
                port -> logger.log(Level.WARNING, message, new IllegalStateException("spec-exception")));

        assertMessageOnOneLine(text, message, "spec-thrown", MARKER);
        assertTrue(text.contains(IllegalStateException.class.getName()) && text.contains("spec-exception"),
                "the exception must still be written to sh3d-mcp.log:\n" + SpecLogLines.visible(text));
    }

    /**
     * Заголовок исключения стоит в файле одной строкой: каждая строка с {@code anchor} или {@code marker} содержит
     * оба и имя класса исключения, в ней нет управляющих символов (кроме штатного отступа стека табуляцией в
     * начале строки), и снятием экранирования из неё восстанавливается {@code message}.
     */
    private static void assertExceptionHeaderOnOneLine(String text, String message, String anchor, String marker,
                                                       String className) {
        boolean recovered = false;
        int seen = 0;
        for (String line : lines(text)) {
            if (!line.contains(anchor) && !line.contains(marker)) {
                continue;
            }
            seen++;
            assertTrue(line.contains(anchor) && line.contains(marker) && line.contains(className),
                    "the exception text broke out of its header line in sh3d-mcp.log: ["
                            + SpecLogLines.visible(line) + "] of " + className + ": " + SpecLogLines.visible(message)
                            + "\n" + SpecLogLines.visible(text));
            SpecLogLines.assertNoLineBreak(line.replaceFirst("^\t+", ""), SpecLogLines.visible(message));
            recovered |= SpecLogLines.unescape(line).contains(message);
        }
        assertTrue(seen > 0, "the exception text must reach sh3d-mcp.log: " + SpecLogLines.visible(message)
                + "\n" + SpecLogLines.visible(text));
        assertTrue(recovered, "the exception text must be recoverable by unescaping: "
                + SpecLogLines.visible(message) + "\n" + SpecLogLines.visible(text));
    }

    /** В файле есть кадр стека отдельной строкой: отступ, «at » и метод этого класса. */
    private static void assertStackFramesOnTheirOwnLines(String text) {
        boolean frame = false;
        for (String line : lines(text)) {
            frame |= line.matches("\\s*at " + java.util.regex.Pattern.quote(PluginLogFileSpecTest.class.getName())
                    + "[.$].*");
        }
        assertTrue(frame, "stack frames must stay on their own lines in sh3d-mcp.log:\n" + SpecLogLines.visible(text));
    }

    // Текст исключения — тоже не способ подделать запись: заголовок каждого исключения цепочки (само, Caused by,
    // Suppressed) — одной строкой с именем класса, управляющие символы экранированы; кадры стека — штатными строками.
    @Test
    void exceptionHeadersOfTheWholeChainStayOnOneLine() throws Exception {
        String topText = "spec-top before\nSEVERE: " + MARKER + "-T after";
        String causeText = "spec-cause before SEVERE: " + MARKER + "-C after\u001b[2K";
        String suppressedText = "spec-suppressed before\rSEVERE: " + MARKER + "-S after\u0085";
        IllegalStateException top = new IllegalStateException(topText, new IOException(causeText));
        top.addSuppressed(new IllegalArgumentException(suppressedText));
        Logger logger = Logger.getLogger("com.sh3d.mcp.spec.LogFile");

        String text = runPlugin(home.resolve("chain"), new LinkedHashMap<>(), null,
                port -> logger.log(Level.WARNING, "spec-chain record", top));

        assertAll(
                () -> assertExceptionHeaderOnOneLine(text, topText, "spec-top", MARKER + "-T",
                        IllegalStateException.class.getName()),
                () -> assertExceptionHeaderOnOneLine(text, causeText, "spec-cause", MARKER + "-C",
                        IOException.class.getName()),
                () -> assertExceptionHeaderOnOneLine(text, suppressedText, "spec-suppressed", MARKER + "-S",
                        IllegalArgumentException.class.getName()),
                () -> assertStackFramesOnTheirOwnLines(text));
    }

    // Страховка: обратная косая в сообщении не экранируется — путь Windows в журнале читается как есть.
    @Test
    void backslashesInAMessageAreWrittenAsIs() throws Exception {
        String path = "C:\\Users\\x\\Documents\\home.sh3d";
        Logger logger = Logger.getLogger("com.sh3d.mcp.spec.LogFile");

        String text = runPlugin(home.resolve("backslash"), new LinkedHashMap<>(), null,
                port -> logger.info("Home saved: " + path));

        assertTrue(text.contains("Home saved: " + path), "a Windows path must stay readable in sh3d-mcp.log:\n" + text);
    }

    // ==================== (б) Сквозной путь: команда store_camera ====================

    private static String post(int port, String sessionId, String json, Map<String, List<String>> responseHeaders)
            throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL("http://127.0.0.1:" + port + "/mcp")
                .openConnection(Proxy.NO_PROXY);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setConnectTimeout(5_000);
        c.setReadTimeout(15_000);
        c.setRequestProperty("Content-Type", "application/json");
        c.setRequestProperty("Accept", "application/json, text/event-stream");
        if (sessionId != null) {
            c.setRequestProperty("Mcp-Session-Id", sessionId);
        }
        try (OutputStream out = c.getOutputStream()) {
            out.write(json.getBytes(StandardCharsets.UTF_8));
        }
        int status = c.getResponseCode();
        InputStream in = status < 400 ? c.getInputStream() : c.getErrorStream();
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        if (in != null) {
            try (InputStream is = in) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = is.read(buf)) != -1) {
                    body.write(buf, 0, n);
                }
            }
        }
        if (responseHeaders != null) {
            responseHeaders.putAll(c.getHeaderFields());
        }
        String text = new String(body.toByteArray(), StandardCharsets.UTF_8);
        assertEquals(200, status, "HTTP " + status + ": " + text);
        return text;
    }

    private static void awaitListening(int port) throws InterruptedException {
        for (int i = 0; i < 250; i++) {
            try (Socket ignored = new Socket("127.0.0.1", port)) {
                return;
            } catch (IOException e) {
                Thread.sleep(20);
            }
        }
        fail("the plugin's MCP server did not start on port " + port);
    }

    // Аргумент команды в журнале: имя камеры с переводом строки, переданное через tools/call, не подделывает
    // запись в sh3d-mcp.log. Сервер — тот, что поднимает сам плагин; токен выключен (режим по умолчанию).
    @Test
    void storeCameraNameWithLineBreakStaysOnOneLineOfThePluginLogFile() throws Exception {
        String name = "spec-camera before\nSEVERE: " + MARKER + " after";
        Map<String, String> properties = new LinkedHashMap<>();
        properties.put("sh3d.mcp.autoStart", "true");

        String text = runPlugin(home.resolve("camera"), properties, new Home(), port -> {
            String sessionId = openSession(port);
            String result = post(port, sessionId, "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\","
                    + "\"params\":{\"name\":\"store_camera\",\"arguments\":{\"name\":" + jsonString(name) + "}}}",
                    null);
            assertTrue(result.contains("\"isError\":false"), "precondition: store_camera succeeded: " + result);
        });

        assertMessageOnOneLine(text, name, "spec-camera", MARKER);
    }

    /** Открывает сессию MCP на сервере плагина и возвращает её id. */
    private static String openSession(int port) throws Exception {
        awaitListening(port);
        Map<String, List<String>> headers = new LinkedHashMap<>();
        post(port, null, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{"
                + "\"protocolVersion\":\"2025-03-26\",\"capabilities\":{},"
                + "\"clientInfo\":{\"name\":\"spec\",\"version\":\"1\"}}}", headers);
        for (Map.Entry<String, List<String>> h : headers.entrySet()) {
            if (h.getKey() != null && h.getKey().equalsIgnoreCase("Mcp-Session-Id")) {
                return h.getValue().get(0);
            }
        }
        return fail("precondition: initialize opened a session: " + headers);
    }

    /** Строка JSON: управляющие символы, разделители строк, кавычка и обратная косая — экранированы. */
    private static String jsonString(String value) {
        StringBuilder sb = new StringBuilder("\"");
        for (char c : value.toCharArray()) {
            if (SpecLogLines.breaksLine(c) || c == '"' || c == '\\') {
                sb.append(String.format("\\u%04x", (int) c));
            } else {
                sb.append(c);
            }
        }
        return sb.append('"').toString();
    }

    // Сквозной путь через текст исключения: load_home по каталогу, в имени которого перевод строки (такой каталог
    // создаёт и save_home — он создаёт родительские каталоги), отказывает с исключением, где назван путь. Его
    // заголовок в sh3d-mcp.log — одной строкой с именем класса исключения.
    @Test
    void loadHomeOfADirectoryWithLineBreakKeepsTheExceptionOnItsLine() throws Exception {
        Path directory;
        try {
            directory = Files.createDirectories(home.resolve("homes").resolve("spec-dir before\nSEVERE: "
                    + MARKER + " after"));
        } catch (RuntimeException | IOException e) {
            assumeTrue(false, "this file system does not allow a line break in a file name: " + e);
            return;
        }
        String path = directory.toAbsolutePath().normalize().toString();
        Map<String, String> properties = new LinkedHashMap<>();
        properties.put("sh3d.mcp.autoStart", "true");

        String text = runPlugin(home.resolve("load"), properties, new Home(), port -> {
            String sessionId = openSession(port);
            String result = post(port, sessionId, "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\","
                    + "\"params\":{\"name\":\"load_home\",\"arguments\":{\"filePath\":" + jsonString(path)
                    + "}}}", null);
            assertTrue(result.contains("\"isError\":true"), "precondition: load_home refused a directory: " + result);
        });

        assertExceptionHeaderOnOneLine(text, path, "spec-dir", MARKER, "UnsafeHomeFileException");
    }

    // ==================== (в) Настройка sh3d.mcp.logLevel ====================

    private static void writeConfigFile(Path userHome, String key, String value) throws IOException {
        String saved = System.getProperty("user.home");
        try {
            System.setProperty("user.home", userHome.toString());
            Path config = PluginConfig.resolveLogPath().resolveSibling("sh3d-mcp.properties");
            Files.createDirectories(config.getParent());
            Properties props = new Properties();
            props.setProperty(key, value);
            try (OutputStream out = Files.newOutputStream(config)) {
                props.store(out, "spec");
            }
        } finally {
            System.setProperty("user.home", saved);
        }
    }

    // Нераспознанный уровень журнала из настройки (системное свойство или sh3d-mcp.properties) с переводом строки
    // не подделывает запись в sh3d-mcp.log: предупреждение о нём — одной строкой, значение восстанавливается.
    @Test
    void invalidLogLevelWithLineBreakStaysOnOneLineOfThePluginLogFile() throws Exception {
        String value = "spec-level before\nSEVERE: " + MARKER + " after";

        Map<String, String> asProperty = new LinkedHashMap<>();
        asProperty.put("sh3d.mcp.logLevel", value);
        String fromProperty = runPlugin(home.resolve("level-property"), asProperty, null, port -> { });

        Path fileHome = home.resolve("level-file");
        writeConfigFile(fileHome, "sh3d.mcp.logLevel", value);
        String fromFile = runPlugin(fileHome, new LinkedHashMap<>(), null, port -> { });

        assertAll(
                () -> assertMessageOnOneLine(fromProperty, value, "spec-level", MARKER),
                () -> assertMessageOnOneLine(fromFile, value, "spec-level", MARKER));
    }
}
