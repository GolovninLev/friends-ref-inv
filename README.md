# Friends Referral Inv

HTTP API для регистрации пользователей по реферальному коду, отправки заявок в друзья и управления дружескими связями.

## О проекте

Бэкенд-сервис, который позволит пользователям приложения приглашать знакомых по персональному реферальному коду или ссылке и добавлять друг друга в друзья.

## Технологии

- Java 17 и Maven;
- встроенный HTTP-сервер JDK (`HttpServer`), без Spring;
- PostgreSQL 17, JDBC и пул соединений HikariCP;
- Flyway для миграций схемы;
- Jackson для JSON;
- JUnit 5 для тестов;
- Docker Compose для локального PostgreSQL и контейнерного запуска API.

## Архитектура

Запрос проходит через HTTP-сервер и маршрутизатор в контроллер, затем в сервис с бизнес-правилами и JDBC-репозиторий. Репозитории работают с PostgreSQL; сервисы используют транзакционный менеджер для атомарных операций.

- `controller` — HTTP-маршруты, чтение запросов и формирование ответов;
- `service` — правила заявок и дружбы;
- `repository` — SQL-доступ к данным;
- `model` и `dto` — доменные модели и форматы API;
- `database` — миграции, пул соединений и транзакции;
- `server`, `common`, `config` — HTTP-инфраструктура, общая валидация и конфигурация.

Модель данных представляет три основные таблицы: `users` (ID, реферальный код и ссылка `invited_by` на пригласившего), `friend_requests` (отправитель, получатель и статус заявки) и `friendships` (пара ID пользователей и дата создания). Миграции Flyway лежат в `src/main/resources/db/migration`.

## Запуск проекта

### Требования

- JDK 17;
- Maven 3.9 или совместимый;
- Docker Desktop с работающим Docker Engine и Docker Compose.

Для локального запуска API нужен свободный порт `8080`, для базы — `5432`. Параметры БД по умолчанию: `referral`, пользователь `postgres`, пароль `password`.

### Вариант 1: API и PostgreSQL в Docker Compose (рекомендован)

```powershell
docker compose up --build -d
```

Проверить состояние:

```powershell
docker compose ps
```

Остановить сервисы:

```powershell
docker compose down
```

### Вариант 2: API локально, PostgreSQL в Docker

Из корня проекта запустите базу и приложение:

```powershell
docker compose up -d db
mvn exec:java
```

При старте приложение применит миграции. Проверка готовности:

```powershell
curl http://localhost:8080/health
```

Ожидаемый ответ: `{"status":"ok"}`

## HTTP API

| Метод и путь | Заголовки | Тело запроса | Успешный ответ | Назначение |
|---|---|---|---|---|
| `GET /health` | — | — | `200`, `{"status":"ok"}` | Проверка доступности сервера |
| `POST /users` | — | `{"login":"alice"}` или `{"login":"bob","referralCode":"<UUID>"}` | `201`, объект с `id` и `referralCode` | Регистрация пользователя; код необязателен |
| `GET /users/me/referral-code` | `X-User-Id` | — | `200`, `{"referralCode":"<UUID>"}` | Получить свой код приглашения |
| `GET /users/me/invitees` | `X-User-Id` | — | `200`, `{"invitees":[{"id":...,"login":"..."}],"totalCount":1}` | Список прямых приглашённых и их общее количество |
| `POST /friend-requests` | `X-User-Id` | `{"recipientId":123}` | `200`, объект заявки | Создать заявку или вернуть уже существующую исходящую `pending` |
| `GET /friend-requests/incoming` | `X-User-Id` | — | `200`, массив заявок | Получить входящие заявки со статусом `pending` |
| `POST /friend-requests/{requestId}/accept` | `X-User-Id` | — | `200`, объект заявки со статусом `accepted` | Принять входящую заявку; создаёт дружбу |
| `POST /friend-requests/{requestId}/reject` | `X-User-Id` | — | `200`, объект заявки со статусом `rejected` | Отклонить входящую заявку |
| `GET /friends` | `X-User-Id` | — | `200`, массив объектов `{"id":...,"login":"..."}` | Получить список друзей |
| `DELETE /friends/{friendId}` | `X-User-Id` | — | `204`, без тела | Удалить дружескую связь; повторное удаление допустимо |

Объект заявки содержит `id`, `senderId`, `recipientId` и `status`.

Ошибки API возвращаются в JSON с кодом и сообщением. 
Возможные ошибки:

| Код | Значение |
|---|---|
| `400` | Неверный запрос, ID или бизнес-ограничение |
| `401` | Нет `X-User-Id` или пользователь не найден |
| `404` | Ресурс не найден | 
| `409` | Конфликт решения заявки | 
| `500` | Внутренняя ошибка |

## Тестирование

### JUnit 5. 
Для полного набора необходим доступный PostgreSQL в базе `referral`

```powershell
docker compose up -d db
mvn test
```

Проверки охватывают контроллеры, сервисную логику, JDBC-репозиторий, миграцию PostgreSQL и сквозные HTTP-сценарии.

## Postman

Коллекция для ручной проверки API: [`docs/testing/Friends Referral Inv.postman_collection.json`](docs/testing/Friends%20Referral%20Inv.postman_collection.json). Импортируйте JSON-файл в Postman, запустите API и укажите переменную `baseUrl` (по умолчанию `http://localhost:8080`). В коллекции есть демонстрационные и негативные сценарии; запросы демонстрации потока выполнять по порядку.

