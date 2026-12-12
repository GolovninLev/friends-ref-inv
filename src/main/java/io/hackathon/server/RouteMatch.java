package io.hackathon.server;

import java.util.Map;

public record RouteMatch(
        Map<String, String> pathParameters
) {

    public String getPathParameter(String name) {
        return pathParameters.get(name);
    }
}