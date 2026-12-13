package io.hackathon.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import io.hackathon.common.exception.HttpException;
import io.hackathon.common.http.CurrentUserIdProvider;
import io.hackathon.common.http.RequestBodyReader;
import io.hackathon.dto.FriendRequestResponse;
import io.hackathon.dto.SendFriendRequestRequest;
import io.hackathon.server.HttpResponse;
import io.hackathon.server.RouteMatch;
import io.hackathon.server.Router;
import io.hackathon.service.FriendRequestService;

import java.io.IOException;

/** HTTP-адаптер модуля заявок. Права и бизнес-правила проверяет сервис. */
public class FriendRequestController {

    private final FriendRequestService service;

    public FriendRequestController(FriendRequestService service) {
        this.service = service;
    }

    public void registerRoutes(Router router) {
        router.addRoute("POST", "/friend-requests", this::send);
        router.addRoute("GET", "/friend-requests/incoming", this::getIncomingPending);
        router.addRoute("POST", "/friend-requests/{requestId}/accept", this::accept);
        router.addRoute("POST", "/friend-requests/{requestId}/reject", this::reject);
    }

    private void send(HttpExchange exchange, RouteMatch routeMatch) throws IOException {
        long currentUserId = CurrentUserIdProvider.requireCurrentUserId(exchange);
        SendFriendRequestRequest request = readSendRequest(exchange);
        FriendRequestResponse response = FriendRequestResponse.from(
            service.send(currentUserId, request.recipientId())
        );
        HttpResponse.sendOk(exchange, response);
    }

    private void getIncomingPending(HttpExchange exchange, RouteMatch routeMatch) throws IOException {
        long currentUserId = CurrentUserIdProvider.requireCurrentUserId(exchange);
        var response = service.getIncomingPending(currentUserId).stream()
            .map(FriendRequestResponse::from)
            .toList();
        HttpResponse.sendOk(exchange, response);
    }

    private void accept(HttpExchange exchange, RouteMatch routeMatch) throws IOException {
        long currentUserId = CurrentUserIdProvider.requireCurrentUserId(exchange);
        long requestId = readRequestId(routeMatch);
        HttpResponse.sendOk(exchange, FriendRequestResponse.from(service.accept(currentUserId, requestId)));
    }

    private void reject(HttpExchange exchange, RouteMatch routeMatch) throws IOException {
        long currentUserId = CurrentUserIdProvider.requireCurrentUserId(exchange);
        long requestId = readRequestId(routeMatch);
        HttpResponse.sendOk(exchange, FriendRequestResponse.from(service.reject(currentUserId, requestId)));
    }

    private long readRequestId(RouteMatch routeMatch) {
        try {
            return Long.parseLong(routeMatch.getPathParameter("requestId"));
        } catch (NumberFormatException exception) {
            throw HttpException.badRequest("INVALID_REQUEST_ID", "Request id must be a 64-bit integer");
        }
    }

    private SendFriendRequestRequest readSendRequest(HttpExchange exchange) {
        // Long при обычной десериализации Jackson может принимать строки и дроби.
        // Проверяем JSON-тип до создания DTO, чтобы ID не округлялся и не обрезался.
        JsonNode body = RequestBodyReader.readJson(exchange, JsonNode.class);
        if (!body.isObject()) {
            throw HttpException.badRequest("INVALID_REQUEST_BODY", "Request body must contain a JSON object");
        }
        JsonNode recipientId = body.get("recipientId");
        if (recipientId == null || recipientId.isNull()) {
            throw HttpException.badRequest("RECIPIENT_ID_REQUIRED", "recipientId is required");
        }
        if (body.size() != 1) {
            throw HttpException.badRequest("INVALID_REQUEST_BODY", "Only recipientId is allowed in the request body");
        }
        if (!recipientId.isIntegralNumber() || !recipientId.canConvertToLong()) {
            throw HttpException.badRequest("INVALID_RECIPIENT_ID", "recipientId must be a 64-bit integer");
        }
        return new SendFriendRequestRequest(recipientId.longValue());
    }
}
