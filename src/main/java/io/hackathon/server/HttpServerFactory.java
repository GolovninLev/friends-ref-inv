package io.hackathon.server;

import com.sun.net.httpserver.HttpServer;
import io.hackathon.config.ServerConfig;
import io.hackathon.server.middleware.GlobalExceptionHandler;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.concurrent.Executor;

public final class HttpServerFactory {

    private HttpServerFactory() {}

    public static HttpServer create(
            ServerConfig config,
            Router router,
            Executor executor
    ) throws IOException {
        HttpServer server = HttpServer.create(
                new InetSocketAddress(
                        config.host(),
                        config.port()
                ),
                0
        );

        server.createContext(
                "/",
                new GlobalExceptionHandler(router)
        );

        server.setExecutor(executor);

        return server;
    }
}