package io.hackathon.server;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;

public final class HttpResponse {

    private HttpResponse() {}

    public static void sendJson(
            HttpExchange exchange,
            int statusCode,
            Object body
    ) throws IOException {

        byte[] responseBody;

        try {
            responseBody = JsonMapper.getInstance()
                    .writeValueAsBytes(body);
        } catch (JsonProcessingException exception) {
            throw new IOException(
                    "Failed to serialize response",
                    exception
            );
        }

        exchange.getResponseHeaders().set(
                "Content-Type",
                "application/json; charset=UTF-8"
        );

        exchange.sendResponseHeaders(
                statusCode,
                responseBody.length
        );

        try (var outputStream = exchange.getResponseBody()) {
            outputStream.write(responseBody);
        }
    }

    public static void sendOk(
            HttpExchange exchange,
            Object body
    ) throws IOException {
        sendJson(exchange, 200, body);
    }

    public static void sendNoContent(
            HttpExchange exchange
    ) throws IOException {
        exchange.sendResponseHeaders(204, -1);
        exchange.close();
    }
}