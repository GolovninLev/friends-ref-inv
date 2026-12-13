package io.hackathon.common.http;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.sun.net.httpserver.HttpExchange;
import io.hackathon.common.exception.HttpException;
import io.hackathon.server.JsonMapper;

import java.io.IOException;
import java.io.InputStream;

public final class RequestBodyReader {

    private static final int MAX_BODY_SIZE = 1024 * 1024;

    private RequestBodyReader() {
    }

    public static <T> T readJson(
            HttpExchange exchange,
            Class<T> type
    ) {
        String contentType = exchange.getRequestHeaders()
                .getFirst("Content-Type");

        if (contentType == null ||
                !contentType
                        .split(";", 2)[0]
                        .trim()
                        .equalsIgnoreCase("application/json")
        ) {

            throw HttpException.badRequest(
                    "INVALID_CONTENT_TYPE",
                    "Content-Type must be application/json"
            );
        }

        try (InputStream inputStream = exchange.getRequestBody()) {

            byte[] body = inputStream.readNBytes(MAX_BODY_SIZE + 1);

            if (body.length > MAX_BODY_SIZE) {
                throw HttpException.badRequest(
                        "REQUEST_BODY_TOO_LARGE",
                        "Request body exceeds the maximum allowed size"
                );
            }

            if (body.length == 0) {
                throw HttpException.badRequest(
                        "EMPTY_REQUEST_BODY",
                        "Request body must not be empty"
                );
            }

            T result = JsonMapper.getInstance().readerFor(type)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readValue(body);

            if (result == null) {
                throw HttpException.badRequest(
                        "INVALID_REQUEST_BODY",
                        "Request body must contain a JSON object"
                );
            }

            return result;

        } catch (JsonProcessingException exception) {
            throw HttpException.badRequest(
                    "INVALID_JSON",
                    "Request body contains invalid JSON"
            );

        } catch (IOException exception) {
            throw new IllegalStateException(
                    "Failed to read request body",
                    exception
            );
        }
    }
}
