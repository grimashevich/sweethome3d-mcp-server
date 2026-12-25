package com.sh3d.mcp.plugin;

import com.eteks.sweethome3d.plugin.PluginAction;
import com.sh3d.mcp.SpecLogCapture;
import com.sh3d.mcp.config.PluginConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;
import org.mockito.ArgumentCaptor;

import javax.swing.JLabel;
import javax.swing.JCheckBox;
import javax.swing.JOptionPane;
import javax.swing.SwingUtilities;
import java.awt.Component;
import java.awt.Color;
import java.awt.Container;
import java.awt.GraphicsEnvironment;
import java.awt.Window;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.text.MessageFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.ResourceBundle;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.stream.Stream;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mockStatic;

/** Отдельная JVM для каждого сценария сохраняет настоящий смысл ограничения «один раз за процесс». */
class StartupConfigWarningSpecTest {
    @TempDir Path temporary;

    private void probe(String scenario, boolean headless) throws Exception {
        assumeTrue(System.getenv("APPDATA") == null || System.getenv("APPDATA").isEmpty(), "Требуется пустой APPDATA");
        Path output = temporary.resolve("probe.log");
        String java = Paths.get(System.getProperty("java.home"), "bin", "java").toString();
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        Process process = new ProcessBuilder(java, "-XX:+EnableDynamicAgentLoading",
                "-Djava.awt.headless=" + headless, "-Duser.language=en", "-Duser.country=US",
                "-Duser.home=" + temporary.resolve("user-home"), "-cp", classpath, Probe.class.getName(), scenario)
                .redirectErrorStream(true).redirectOutput(output.toFile()).start();
        try {
            boolean finished = process.waitFor(40, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
            }
            String text = Files.readString(output, StandardCharsets.UTF_8);
            assertTrue(finished, "Сценарий не завершился за 40 секунд: " + scenario + "\n" + text);
            assertEquals(0, process.exitValue(), "Сценарий " + scenario + " завершился с ошибкой:\n" + text);
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
            }
        }
    }

    @Test void warningsNotifyOnceAcrossHomesAndServerRecreation() throws Exception { probe("once", false); }
    @Test void cleanConfigurationDoesNotNotify() throws Exception { probe("clean", false); }
    @Test void notificationIsQueuedOnSwingAndDoesNotBlockGetActions() throws Exception { probe("deferred", false); }
    @Test void defaultNotifierUsesLocalizedWarningDialog() throws Exception { probe("default", false); }
    @Test void headlessUnreadableConfigurationWarnsInPluginLogWithoutDialog() throws Exception { probe("headless", true); }
    @Test void menuDialogsUseWarningsOfSharedServerConfiguration() throws Exception { probe("menu", false); }
    @Test void malformedUnicodeReachesStartupDialogSettingsAndLog() throws Exception { probe("malformed-unicode", false); }
    @Test void unescapedWindowsPropertyReachesStartupDialogSettingsAndLog() throws Exception { probe("windows-property", false); }

    @Test
    void danglingSymlinkReachesStartupDialogSettingsAndLog() throws Exception {
        assumeTrue(Files.getFileStore(temporary).supportsFileAttributeView("posix"), "Требуется POSIX");
        probe("dangling-symlink", false);
    }

    @Test
    void windowsBackslashesRemainCopyableInStartupDialogSettingsAndLog() throws Exception {
        assumeTrue(Files.getFileStore(temporary).supportsFileAttributeView("posix"), "Требуется POSIX");
        probe("backslash-path", false);
    }

    @Test
    void pathLineSeparatorsRemainEscapedInStartupDialogSettingsAndLog() throws Exception {
        assumeTrue(Files.getFileStore(temporary).supportsFileAttributeView("posix"), "Требуется POSIX");
        probe("path-controls", false);
    }

    /** Самостоятельная точка входа дочерней JVM; состояние плагина не сбрасывается через приватные поля. */
    public static class Probe {
        private static final List<SH3DMcpPlugin> plugins = new ArrayList<>();
        private static final List<Throwable> asynchronousErrors = new CopyOnWriteArrayList<>();
        private static Path file;

        public static void main(String[] args) throws Exception {
            Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
                asynchronousErrors.add(error);
                error.printStackTrace(System.err);
            });
            System.clearProperty(PluginConfig.REQUIRE_TOKEN_PROPERTY);
            System.setProperty("sh3d.mcp.autoStart", "false");
            System.setProperty("sh3d.mcp.port", "9877");
            System.setProperty("sh3d.mcp.logLevel", "INFO");
            if ("backslash-path".equals(args[0])) {
                System.setProperty("user.home", Paths.get(System.getProperty("user.home"))
                        .resolve("C:\\users\\alice").toString());
            } else if ("path-controls".equals(args[0])) {
                System.setProperty("user.home", Paths.get(System.getProperty("user.home"))
                        .resolve("before-\r\n\u2028\u2029-after").toString());
            }
            Path home = Paths.get(System.getProperty("user.home"));
            Path log = PluginConfig.resolveLogPath();
            assertTrue(log != null && log.startsWith(home), "Журнал должен находиться во временной папке");
            Files.createDirectories(log.getParent());
            file = log.resolveSibling("sh3d-mcp.properties");
            try {
                switch (args[0]) {
                    case "once": once(); break;
                    case "clean": clean(); break;
                    case "deferred": deferred(); break;
                    case "default": defaultNotifier(); break;
                    case "headless": headless(); break;
                    case "menu": menu(); break;
                    case "malformed-unicode": malformed("\\u123z"); break;
                    case "windows-property": malformed("C:\\users\\alice"); break;
                    case "dangling-symlink": danglingSymlink(); break;
                    case "backslash-path":
                        Files.createDirectory(file);
                        unreadableStartup(file.toString());
                        break;
                    case "path-controls":
                        Files.createDirectory(file);
                        unreadableStartup(file.toString().replace("\r", "\\u000D").replace("\n", "\\u000A")
                                .replace("\u2028", "\\u2028").replace("\u2029", "\\u2029"));
                        break;
                    default: fail("Неизвестный сценарий " + args[0]);
                }
                drainSwing();
                assertEquals(List.of(), asynchronousErrors, "Ошибка в отложенном обработчике Swing");
            } finally {
                onEdt(() -> {
                    for (Window window : Window.getWindows()) window.dispose();
                    destroyAll();
                    return null;
                });
            }
        }

        private static <T> T onEdt(Callable<T> work) throws Exception {
            FutureTask<T> task = new FutureTask<>(work);
            SwingUtilities.invokeAndWait(task);
            return task.get();
        }

        private static void drainSwing() throws Exception { onEdt(() -> null); }

        private static Field notifierField() {
            Field field;
            try {
                field = SH3DMcpPlugin.class.getDeclaredField("startupWarningNotifier");
            } catch (NoSuchFieldException e) {
                return fail("Нет поля SH3DMcpPlugin.startupWarningNotifier типа Consumer<List<String>>", e);
            }
            int modifiers = field.getModifiers();
            assertTrue(Modifier.isStatic(modifiers), "startupWarningNotifier должно быть статическим");
            assertFalse(Modifier.isPublic(modifiers) || Modifier.isProtected(modifiers) || Modifier.isPrivate(modifiers),
                    "startupWarningNotifier должно иметь package-private доступ");
            assertEquals(Consumer.class, field.getType());
            assertEquals("java.util.function.Consumer<java.util.List<java.lang.String>>", field.getGenericType().getTypeName());
            field.setAccessible(true);
            return field;
        }

        private static void replaceNotifier(Consumer<List<String>> consumer) throws Exception {
            notifierField().set(null, consumer);
        }

        private static void configValue(String value) throws Exception {
            Files.write(file, (PluginConfig.REQUIRE_TOKEN_PROPERTY + "=" + value + "\n")
                    .getBytes(StandardCharsets.ISO_8859_1));
        }

        private static List<String> expectedWarnings() {
            List<String> result = new ArrayList<>();
            PluginConfig.load(result::add);
            return result;
        }

        private static PluginAction[] startHome() {
            SH3DMcpPlugin plugin = new SH3DMcpPlugin();
            plugins.add(plugin);
            return plugin.getActions();
        }

        private static void destroyAll() {
            for (int i = plugins.size() - 1; i >= 0; i--) plugins.get(i).destroy();
            plugins.clear();
        }

        private static void once() throws Exception {
            configValue("first-warning-marker");
            List<String> expected = expectedWarnings();
            assertEquals(1, expected.size());
            List<List<String>> notifications = new CopyOnWriteArrayList<>();
            replaceNotifier(warnings -> notifications.add(new ArrayList<>(warnings)));
            onEdt(() -> { startHome(); startHome(); startHome(); return null; });
            drainSwing();
            assertEquals(List.of(expected), notifications, "Несколько окон должны дать одно предупреждение");
            onEdt(() -> { destroyAll(); return null; });
            configValue("second-warning-marker");
            onEdt(() -> { startHome(); return null; });
            drainSwing();
            assertEquals(List.of(expected), notifications, "Пересоздание сервера не начинает новый процесс");
        }

        private static void clean() throws Exception {
            configValue("false");
            List<List<String>> notifications = new CopyOnWriteArrayList<>();
            replaceNotifier(warnings -> notifications.add(new ArrayList<>(warnings)));
            onEdt(() -> { startHome(); startHome(); return null; });
            drainSwing();
            assertTrue(notifications.isEmpty(), "Без предупреждений окно не показывается");
        }

        private static void deferred() throws Exception {
            configValue("queued-warning-marker");
            CountDownLatch returned = new CountDownLatch(1);
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            AtomicBoolean insideGetActions = new AtomicBoolean();
            AtomicBoolean calledInside = new AtomicBoolean();
            AtomicBoolean calledOnEdt = new AtomicBoolean();
            replaceNotifier(warnings -> {
                calledInside.set(insideGetActions.get());
                calledOnEdt.set(SwingUtilities.isEventDispatchThread());
                entered.countDown();
                try {
                    if (!release.await(25, TimeUnit.SECONDS)) throw new AssertionError("Окно не было освобождено тестом");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                }
            });
            try {
                SwingUtilities.invokeLater(() -> {
                    insideGetActions.set(true);
                    try { startHome(); }
                    finally { insideGetActions.set(false); returned.countDown(); }
                });
                assertTrue(returned.await(10, TimeUnit.SECONDS), "getActions не должен ждать закрытия окна");
                assertTrue(entered.await(10, TimeUnit.SECONDS), "Предупреждение должно быть доставлено через очередь Swing");
                assertFalse(calledInside.get(), "Уведомление нельзя вызывать внутри getActions");
                assertTrue(calledOnEdt.get(), "Окно должно открываться в потоке событий Swing");
            } finally {
                release.countDown();
            }
            drainSwing();
        }

        @SuppressWarnings("unchecked")
        private static void defaultNotifier() throws Exception {
            Consumer<List<String>> notifier = (Consumer<List<String>>) notifierField().get(null);
            assertNotNull(notifier, "Уведомитель по умолчанию должен быть установлен");
            ResourceBundle bundle = ResourceBundle.getBundle("com.sh3d.mcp.plugin.McpPlugin", Locale.getDefault());
            List<String> warnings = List.of("Cannot read config-default-marker; token is required",
                    "Invalid second-default-marker; token is required");
            String placeholder = "WARNING-PLACEHOLDER-MARKER";
            String template = MessageFormat.format(bundle.getString("dialog.token.configWarning.message"), placeholder);
            assertTrue(template.contains(placeholder), "Текст окна должен подставлять предупреждения");
            String templateRegex = Stream.of(template.split(Pattern.quote(placeholder), -1))
                    .map(Pattern::quote).collect(Collectors.joining("(?s:.*)"));
            String title = bundle.getString("dialog.token.configWarning.title");
            onEdt(() -> {
                // Статическая заглушка действует именно в потоке, где вызывается JOptionPane.
                try (MockedStatic<JOptionPane> panes = mockStatic(JOptionPane.class)) {
                    ArgumentCaptor<Object> message = ArgumentCaptor.forClass(Object.class);
                    notifier.accept(warnings);
                    panes.verify(() -> JOptionPane.showMessageDialog(nullable(Component.class), message.capture(), eq(title),
                            eq(JOptionPane.WARNING_MESSAGE)));
                    assertInstanceOf(String.class, message.getValue());
                    String text = (String) message.getValue();
                    assertTrue(text.matches(templateRegex), "Нужен локализованный текст сообщения: " + text);
                    for (String warning : warnings) assertTrue(text.contains(warning), text);
                }
                return null;
            });
        }

        private static String pluginLog() throws Exception {
            StringBuilder result = new StringBuilder();
            try (Stream<Path> paths = Files.list(file.getParent())) {
                for (Path path : (Iterable<Path>) paths::iterator) {
                    String name = path.getFileName().toString();
                    if (name.startsWith("sh3d-mcp.log") && !name.endsWith(".lck")) {
                        result.append(Files.readString(path, StandardCharsets.UTF_8));
                    }
                }
            }
            return result.toString();
        }

        private static void malformed(String value) throws Exception {
            Files.write(file, ("sh3d.mcp.requireToken=false\ncustom.invalid=" + value + "\n")
                    .getBytes(StandardCharsets.ISO_8859_1));
            unreadableStartup(file.toString());
        }

        private static void danglingSymlink() throws Exception {
            Path target = file.resolveSibling("missing-config-target.properties");
            Files.createSymbolicLink(file, target.getFileName());
            assertTrue(Files.exists(file, LinkOption.NOFOLLOW_LINKS));
            assertFalse(Files.exists(target));
            unreadableStartup(file.toString());
        }

        private static void unreadableStartup(String expectedPath) throws Exception {
            List<List<String>> notifications = new CopyOnWriteArrayList<>();
            replaceNotifier(warnings -> notifications.add(new ArrayList<>(warnings)));
            List<String> logged;
            String warning;
            try (SpecLogCapture capture = new SpecLogCapture()) {
                PluginAction[] actions = assertDoesNotThrow(() -> onEdt(Probe::startHome),
                        "Ошибка файла не должна срывать инициализацию плагина");
                drainSwing();
                assertEquals(1, notifications.size(), "Нужно одно уведомление при запуске");
                assertEquals(1, notifications.get(0).size(), "Нужно одно предупреждение о файле");
                warning = notifications.get(0).get(0);
                assertTrue(warning.contains(expectedPath), warning);
                assertFalse(warning.codePoints().anyMatch(c -> Character.isISOControl(c) || c == 0x2028 || c == 0x2029),
                        "Диагностика пути должна занимать одну строку");
                onEdt(() -> {
                    PluginAction settings = Stream.of(actions).filter(action -> action instanceof McpSettingsAction)
                            .findFirst().orElseThrow(() -> new AssertionError("Нет пункта меню настроек"));
                    settings.execute();
                    McpSettingsDialog dialog = Stream.of(Window.getWindows())
                            .filter(window -> window instanceof McpSettingsDialog && window.isShowing())
                            .map(window -> (McpSettingsDialog) window).findFirst()
                            .orElseThrow(() -> new AssertionError("Не открылось окно настроек"));
                    try {
                        JLabel label = descendants(dialog).stream().filter(c -> "tokenWarningLabel".equals(c.getName()))
                                .filter(c -> c instanceof JLabel).map(c -> (JLabel) c).findFirst()
                                .orElseThrow(() -> new AssertionError("Нет предупреждения о файле в настройках"));
                        assertTrue(label.isShowing());
                        assertTrue(label.getText().contains(warning), label.getText());
                        Color color = label.getForeground();
                        assertTrue(color.getRed() >= 150 && color.getGreen() <= 100 && color.getBlue() <= 100);
                        ResourceBundle bundle = ResourceBundle.getBundle("com.sh3d.mcp.plugin.McpPlugin", Locale.getDefault());
                        JCheckBox checkbox = descendants(dialog).stream().filter(c -> c instanceof JCheckBox)
                                .map(c -> (JCheckBox) c).filter(c -> bundle.getString("dialog.token.require").equals(c.getText()))
                                .findFirst().orElseThrow(() -> new AssertionError("Нет галочки режима токена"));
                        assertTrue(checkbox.isSelected(), "Непрочитанный файл должен включать токен");
                    } finally {
                        dialog.dispose();
                    }
                    destroyAll();
                    return null;
                });
                logged = capture.warnings();
            }
            String text = pluginLog();
            assertAll(
                    () -> assertEquals(1L, logged.stream().filter(message -> message.contains(warning)).count(),
                            "В журнал нужно доставить одно предупреждение о файле"),
                    () -> assertTrue(text.contains(warning), "В файл журнала нужен тот же текст: " + text),
                    () -> assertEquals(1L, text.lines().filter(line -> line.contains(expectedPath)).count(),
                            "Путь должен оставаться на одной строке файла журнала: " + text));
        }

        private static void headless() throws Exception {
            assertTrue(GraphicsEnvironment.isHeadless());
            Files.createDirectory(file);
            List<String> warnings = expectedWarnings();
            List<String> loggedWarnings;
            try (SpecLogCapture capture = new SpecLogCapture()) {
                onEdt(() -> { startHome(); return null; });
                drainSwing();
                onEdt(() -> { destroyAll(); return null; });
                loggedWarnings = capture.warnings();
            }
            String text = pluginLog();
            assertFalse(text.isEmpty(), "Плагин должен записать журнал");
            assertTrue(text.contains(file.toString()), "Предупреждение о непрочитанном файле должно попасть в журнал:\n" + text);
            assertEquals(1, warnings.size(), "Загрузка должна выдать одно предупреждение о файле");
            assertTrue(text.contains(warnings.get(0)), "В журнале нужен тот же текст, что и в обработчике");
            assertTrue(loggedWarnings.stream().anyMatch(w -> w.contains(warnings.get(0))),
                    "Сообщение о файле должно иметь уровень предупреждения: " + loggedWarnings);
            for (Window window : Window.getWindows()) assertFalse(window.isShowing());
        }

        private static List<Component> descendants(Component root) {
            List<Component> result = new ArrayList<>();
            result.add(root);
            if (root instanceof Container) {
                for (Component child : ((Container) root).getComponents()) result.addAll(descendants(child));
            }
            return result;
        }

        private static void menu() throws Exception {
            replaceNotifier(warnings -> { });
            configValue("shared-config-warning-marker");
            List<String> expected = expectedWarnings();
            assertEquals(1, expected.size());
            PluginAction[] first = onEdt(Probe::startHome);
            // У второго окна другая конфигурация, но сервер продолжает работать с первоначальной.
            configValue("false");
            assertTrue(expectedWarnings().isEmpty());
            PluginAction[] second = onEdt(Probe::startHome);
            for (PluginAction[] actions : new PluginAction[][] {first, second}) {
                onEdt(() -> {
                    PluginAction settings = Stream.of(actions).filter(action -> action instanceof McpSettingsAction)
                            .findFirst().orElseThrow(() -> new AssertionError("Нет пункта меню настроек"));
                    settings.execute();
                    List<McpSettingsDialog> visible = new ArrayList<>();
                    for (Window window : Window.getWindows()) {
                        if (window instanceof McpSettingsDialog && window.isShowing()) visible.add((McpSettingsDialog) window);
                    }
                    assertEquals(1, visible.size(), "Пункт меню должен открыть окно настроек");
                    McpSettingsDialog dialog = visible.get(0);
                    JLabel label = descendants(dialog).stream().filter(c -> "tokenWarningLabel".equals(c.getName()))
                            .filter(c -> c instanceof JLabel).map(c -> (JLabel) c).findFirst()
                            .orElseThrow(() -> new AssertionError("Окно из меню не получило предупреждения общего сервера"));
                    assertTrue(label.isShowing());
                    for (String warning : expected) assertTrue(label.getText().contains(warning), label.getText());
                    dialog.dispose();
                    return null;
                });
            }
        }
    }
}
