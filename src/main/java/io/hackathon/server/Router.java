package io.hackathon.server;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import io.hackathon.common.exception.HttpException;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class Router implements HttpHandler {

    private final List<Route> routes = new ArrayList<>();

    public void addRoute(
            String method,
            String path,
            RequestHandler handler
    ) {
        String normalizedMethod = method.toUpperCase();
        String normalizedPath = normalizePath(path);

        boolean alreadyRegistered = routes.stream()
                .anyMatch(route ->
                        route.method().equals(normalizedMethod)
                                && route.path().equals(normalizedPath)
                );

        if (alreadyRegistered) {
            throw new IllegalArgumentException(
                    "Route already registered: "
                            + normalizedMethod + " " + normalizedPath
            );
        }

        routes.add(new Route(
                normalizedMethod,
                normalizedPath,
                handler
        ));
    }

    @Override
    public void handle(HttpExchange exchange) throws java.io.IOException {
        String method = exchange.getRequestMethod().toUpperCase();
        String path = normalizePath(
                exchange.getRequestURI().getPath()
        );

        boolean pathExists = false;

        for (Route route : routes) {
            Map<String, String> parameters =
                    matchPath(route.path(), path);

            if (parameters == null) {
                continue;
            }

            pathExists = true;

            if (!route.method().equals(method)) {
                continue;
            }

            try {
                route.handler().handle(
                        exchange,
                        new RouteMatch(Map.copyOf(parameters))
                );

            } catch (HttpException exception) {
                throw exception;

            } catch (RuntimeException exception) {
                throw exception;

            } catch (Exception exception) {
                throw new java.io.IOException(
                        "Request handler failed",
                        exception
                );
            }

            return;
        }

        if (pathExists) {
            throw HttpException.badRequest(
                    "METHOD_NOT_ALLOWED",
                    "Unsupported HTTP method"
            );
        }

        throw HttpException.notFound(
                "ROUTE_NOT_FOUND",
                "Requested route was not found"
        );
    }

    private Map<String, String> matchPath(
            String routePath,
            String requestPath
    ) {
        String[] routeSegments = splitPath(routePath);
        String[] requestSegments = splitPath(requestPath);

        if (routeSegments.length != requestSegments.length) {
            return null;
        }

        Map<String, String> parameters = new HashMap<>();

        for (int i = 0; i < routeSegments.length; i++) {
            String routeSegment = routeSegments[i];
            String requestSegment = requestSegments[i];

            if (routeSegment.startsWith("{")
                    && routeSegment.endsWith("}")) {

                String parameterName = routeSegment.substring(
                        1,
                        routeSegment.length() - 1
                );

                if (parameterName.isBlank()) {
                    return null;
                }

                parameters.put(parameterName, requestSegment);

            } else if (!routeSegment.equals(requestSegment)) {
                return null;
            }
        }

        return parameters;
    }

    private String[] splitPath(String path) {
        if (path.equals("/")) {
            return new String[0];
        }

        return path.substring(1).split("/");
    }

    private String normalizePath(String path) {
        if (path == null || path.isBlank()) {
            return "/";
        }

        if (!path.startsWith("/")) {
            path = "/" + path;
        }

        if (path.length() > 1 && path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }

        return path;
    }

    private record Route(
            String method,
            String path,
            RequestHandler handler
    ) {
    }
}