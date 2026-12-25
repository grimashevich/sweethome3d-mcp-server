package com.sh3d.mcp.config;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Режим токена в настройке Claude Desktop задаётся только явно: одноаргументные {@code generateMcpJson(int)} и
 * {@code configure(int)}, неявно включавшие токен, отсутствуют: вызов без режима,
 * например из диалога настроек, не должен компилироваться.
 */
class ClaudeDesktopConfiguratorApiSpecTest {

    // Публичные generateMcpJson/configure принимают режим токена: перегрузок без boolean нет.
    @Test
    void everyPublicEntryPointTakesTheTokenModeExplicitly() {
        List<String> implicit = new ArrayList<>();
        for (Method method : ClaudeDesktopConfigurator.class.getDeclaredMethods()) {
            String name = method.getName();
            if (!Modifier.isPublic(method.getModifiers())
                    || !(name.equals("generateMcpJson") || name.equals("configure"))) {
                continue;
            }
            if (!Arrays.asList(method.getParameterTypes()).contains(boolean.class)) {
                implicit.add(method.toGenericString());
            }
        }
        assertEquals(new ArrayList<String>(), implicit, "overloads that imply the token mode must be removed");
    }

    // Страховка: явные двухаргументные точки входа на месте.
    @Test
    void explicitTwoArgumentEntryPointsExist() throws Exception {
        Method generate = ClaudeDesktopConfigurator.class.getMethod("generateMcpJson", int.class, boolean.class);
        Method configure = ClaudeDesktopConfigurator.class.getMethod("configure", int.class, boolean.class);
        assertTrue(Modifier.isStatic(generate.getModifiers()));
        assertTrue(Modifier.isStatic(configure.getModifiers()));
    }
}
