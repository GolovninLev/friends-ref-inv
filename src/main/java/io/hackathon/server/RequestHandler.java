package io.hackathon.server;

import com.sun.net.httpserver.HttpExchange;

@FunctionalInterface
public interface RequestHandler {

    void handle(
            HttpExchange exchange,
            RouteMatch routeMatch
    ) throws Exception;
}