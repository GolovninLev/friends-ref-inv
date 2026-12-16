package io.hackathon.controller;

import com.sun.net.httpserver.HttpExchange;
import io.hackathon.common.exception.HttpException;
import io.hackathon.common.http.CurrentUserIdProvider;
import io.hackathon.dto.FriendResponse;
import io.hackathon.server.HttpResponse;
import io.hackathon.server.RouteMatch;
import io.hackathon.server.Router;
import io.hackathon.service.FriendshipService;

import java.io.IOException;

/** HTTP-адаптер модуля дружбы. Права и бизнес-правила проверяет сервис. */
public class FriendshipController {

    private final FriendshipService service;

    public FriendshipController(FriendshipService service) {
        this.service = service;
    }

    public void registerRoutes(Router router) {
        router.addRoute("GET", "/friends", this::getFriends);
        router.addRoute("DELETE", "/friends/{friendId}", this::removeFriend);
    }

    private void getFriends(HttpExchange exchange, RouteMatch routeMatch) throws IOException {
        long currentUserId = CurrentUserIdProvider.requireCurrentUserId(exchange);
        var response = service.getFriendDetails(currentUserId).stream()
            .map(friend -> new FriendResponse(friend.id(), friend.login()))
            .toList();
        HttpResponse.sendOk(exchange, response);
    }

    private void removeFriend(HttpExchange exchange, RouteMatch routeMatch) throws IOException {
        long currentUserId = CurrentUserIdProvider.requireCurrentUserId(exchange);
        long friendId = readFriendId(routeMatch);
        service.removeFriend(currentUserId, friendId);
        HttpResponse.sendNoContent(exchange);
    }

    private long readFriendId(RouteMatch routeMatch) {
        try {
            return Long.parseLong(routeMatch.getPathParameter("friendId"));
        } catch (NumberFormatException exception) {
            throw HttpException.badRequest("INVALID_FRIEND_ID", "Friend id must be a 64-bit integer");
        }
    }
}
