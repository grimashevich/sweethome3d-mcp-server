package com.sh3d.mcp.http;

import com.sh3d.mcp.SpecLogCapture;
import com.sh3d.mcp.SpecLogLines;
import com.sh3d.mcp.http.SpecHttpSupport.RawResponse;

import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class JdkHttpRejection {
    private static final Pattern SERVER_STARTED = Pattern.compile(Pattern.quote("INFO "
            + HttpMcpServer.class.getName() + ": MCP HTTP server started on http://127.0.0.1:")
            + "([1-9][0-9]{0,4})/mcp");

    private JdkHttpRejection() {
    }

    /** Подтверждает отказ HTTP-парсера JDK до вызова фильтра или обработчика. */
    static boolean check(RawResponse response, SpecLogCapture log, String value,
                         String... diagnostics) {
        if (response.status != 400) {
            return false;
        }
        String context = SpecLogLines.visible(value) + ": " + SpecLogLines.visible(response);
        assertEquals("HTTP/1.1 400 Bad Request", response.statusLine, context);
        assertTrue(Arrays.stream(diagnostics).anyMatch(d -> response.body.equals("<h1>400 Bad Request</h1>" + d)),
                context);
        assertEquals("text/html", response.header("Content-Type"), context);
        assertEquals(Integer.toString(response.body.length()), response.header("Content-Length"), context);
        int headerCount = response.headers.size();
        if (headerCount == 3) {
            assertEquals("close", response.header("Connection"), context);
        } else {
            assertEquals(2, headerCount, context);
        }

        List<String> records = log.texts();
        // Запись о запуске предыдущего сервера тоже может прийти с опозданием.
        records.removeIf(record -> {
            Matcher startup = SERVER_STARTED.matcher(record);
            return startup.matches() && Integer.parseInt(startup.group(1)) <= 65_535;
        });
        assertTrue(records.isEmpty(), "the plugin must not log a request rejected by the JDK: "
                + SpecLogLines.visible(records));
        return true;
    }
}
