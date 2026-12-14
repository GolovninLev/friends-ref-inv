package io.hackathon.server.middleware;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import io.hackathon.common.exception.DatabaseException;
import io.hackathon.common.exception.HttpException;
import io.hackathon.server.HttpResponse;
import io.hackathon.service.exception.FriendRequestException;
import io.hackathon.service.exception.FriendshipException;

import java.io.IOException;

public class GlobalExceptionHandler implements HttpHandler {

    private final HttpHandler delegate;

    public GlobalExceptionHandler(HttpHandler delegate) {
        this.delegate = delegate;
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        try {
            delegate.handle(exchange);
        } catch (HttpException exception) {
            sendError(
                    exchange,
                    exception.getStatusCode(),
                    exception.getErrorCode(),
                    exception.getMessage()
            );
        } catch (FriendRequestException exception) {
            int statusCode = switch (exception.getReason()) {
                case CURRENT_USER_NOT_FOUND -> 401;
                case INVALID_RECIPIENT_ID, SELF_REQUEST, INVALID_REQUEST_ID -> 400;
                case NOT_REQUEST_RECIPIENT -> 403;
                case RECIPIENT_NOT_FOUND, REQUEST_NOT_FOUND -> 404;
                case ALREADY_FRIENDS, REVERSE_REQUEST_EXISTS, DECISION_CONFLICT -> 409;
            };
            sendError(exchange, statusCode, exception.getReason().name(), exception.getMessage());
        } catch (FriendshipException exception) {
            int statusCode = switch (exception.getReason()) {
                case CURRENT_USER_NOT_FOUND -> 401;
                case INVALID_FRIEND_ID, SELF_REMOVAL -> 400;
                case FRIEND_NOT_FOUND -> 404;
            };
            sendError(exchange, statusCode, exception.getReason().name(), exception.getMessage());
        } catch (DatabaseException exception) {
            System.err.println("Database error: " + exception.getMessage());

            sendError(
                    exchange,
                    500,
                    "INTERNAL_SERVER_ERROR",
                    "An internal server error occurred"
            );
        } catch (Exception exception) {
            System.err.println("Request processing error:");
            exception.printStackTrace();

            sendError(
                    exchange,
                    500,
                    "INTERNAL_SERVER_ERROR",
                    "An internal server error occurred"
            );
        } finally {
            exchange.close();
        }
    }

    private void sendError(
            HttpExchange exchange,
            int statusCode,
            String errorCode,
            String message
    ) throws IOException {
        if (exchange.getResponseCode() != -1) {
            return;
        }

        ErrorResponse response = new ErrorResponse(
                new ErrorDetails(errorCode, message)
        );

        HttpResponse.sendJson(exchange, statusCode, response);
    }

    private record ErrorResponse(ErrorDetails error) {}

    private record ErrorDetails(
            String code,
            String message
    ) {}
}
