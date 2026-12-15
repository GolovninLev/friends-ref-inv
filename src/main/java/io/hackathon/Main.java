package io.hackathon;

import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariDataSource;
import io.hackathon.config.AppConfig;
import io.hackathon.controller.FriendRequestController;
import io.hackathon.controller.FriendshipController;
import io.hackathon.controller.UserController;
import io.hackathon.database.DataSourceFactory;
import io.hackathon.database.DatabaseMigrator;
import io.hackathon.database.TransactionManager;
import io.hackathon.repository.JdbcFriendRequestRepository;
import io.hackathon.repository.JdbcFriendshipRepository;
import io.hackathon.repository.JdbcUserRepository;
import io.hackathon.server.HttpResponse;
import io.hackathon.server.HttpServerFactory;
import io.hackathon.server.Router;
import io.hackathon.service.FriendRequestService;
import io.hackathon.service.FriendshipService;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class Main {
    public static void main(String[] args) throws IOException, InterruptedException {
        // 1. Загружаем конфигурацию
        AppConfig config = AppConfig.load();

        // 2. Создаём пул подключений к базе данных
        HikariDataSource dataSource = DataSourceFactory.create(config.database());

        // 3. Создаём пул потоков HTTP-сервера
        ExecutorService executor = Executors.newFixedThreadPool(10);

        try {
            // 4. Выполняем миграции базы данных
            DatabaseMigrator.migrate(dataSource);

            // 5. Создаём маршрутизатор
            Router router = new Router();

            // 6. Регистрируем маршруты
            registerRoutes(router);
            new UserController(new TransactionManager(dataSource), new JdbcUserRepository()).registerRoutes(router);
            new FriendshipController(new FriendshipService(
                    new TransactionManager(dataSource),
                    new JdbcFriendshipRepository(),
                    new JdbcUserRepository()))
                .registerRoutes(router);
            new FriendRequestController(new FriendRequestService(
                    new TransactionManager(dataSource),
                    new JdbcFriendRequestRepository(),
                    new JdbcUserRepository(),
                    new JdbcFriendshipRepository()))
                .registerRoutes(router);

            // 7. Создаём HTTP-сервер
            HttpServer server = HttpServerFactory.create(
                    config.server(),
                    router,
                    executor
            );

            // 8. Запускаем сервер
            server.start();

            System.out.println(
                    "Server started on port "
                            + config.server().port()
            );

            // 9. Настраиваем корректное завершение приложения
            Runtime.getRuntime().addShutdownHook(
                    new Thread(() -> {
                        System.out.println("Stopping server...");

                        server.stop(1);
                        executor.shutdown();
                        dataSource.close();
                    })
            );

            // 10. Удерживаем основной поток
            new CountDownLatch(1).await();

        } catch (Exception | Error e) {
            executor.shutdownNow();
            dataSource.close();
            throw e;
        }
    }

    private static void registerRoutes(Router router) {

        // Здесь регистрируются HTTP-маршруты приложения.

        router.addRoute(
                "GET",
                "/health",
                (exchange, routeMatch) ->
                        HttpResponse.sendOk(
                                exchange,
                                Map.of("status", "ok")
                        )
        );

    }
}
