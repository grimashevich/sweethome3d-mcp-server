package com.sh3d.mcp.http;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.io.InputStream;

/** Ответы без тела с сохранением keep-alive на Java 8 и 11. */
final class BodylessResponse {

    private BodylessResponse() {
    }

    static void send(HttpExchange exchange, int status) throws IOException {
        send(exchange, status, true);
    }

    /** Отказ RequestGuard не должен ждать объявленное, но ещё не присланное тело. */
    static void sendRejection(HttpExchange exchange, int status) throws IOException {
        send(exchange, status, !hasDeclaredBody(exchange.getRequestHeaders()));
    }

    private static void send(HttpExchange exchange, int status, boolean closeRequestBody) throws IOException {
        if (closeRequestBody) {
            // До ответа с длиной -1 HttpServer должен дочитать запрос, иначе Java 8/11 закроет соединение.
            // close() сам дочитывает остаток в пределах лимита HttpServer.
            InputStream requestBody = exchange.getRequestBody();
            if (requestBody != null) {
                requestBody.close();
            }
        }
        exchange.sendResponseHeaders(status, -1);
    }

    private static boolean hasDeclaredBody(Headers headers) {
        if (headers.containsKey("Transfer-Encoding")) {
            return true;
        }
        String contentLength = headers.getFirst("Content-Length");
        if (contentLength == null) {
            return false;
        }
        try {
            return Long.parseLong(contentLength.trim()) > 0;
        } catch (NumberFormatException e) {
            // При некорректной длине тоже не рискуем ждать тело отказанного запроса.
            return true;
        }
    }
}
