# API заявок в друзья

Контроллер: `io.hackathon.controller.FriendRequestController`.
Все успешные операции возвращают HTTP **200** и JSON.
ID — положительные целые числа в диапазоне Java `long`.

## Подключение

Контроллер подключён в `Main` к общему `Router` с настоящими репозиториями
пользователей, заявок и дружбы:

```java
new FriendRequestController(new FriendRequestService(
        new TransactionManager(dataSource),
        new JdbcFriendRequestRepository(),
        new JdbcUserRepository(),
        new JdbcFriendshipRepository()))
    .registerRoutes(router);
```

Сервис получает `TransactionManager`, `FriendRequestRepository`,
`UserLookup` и `FriendshipGateway`. Адаптеры пользователей и дружбы должны
использовать переданный `Connection`, чтобы принятие заявки и создание
дружбы выполнялись в одной транзакции.

Обычный запуск приложения предоставляет маршруты пользователей, заявок и
дружбы. При принятии заявки сервис передаёт один `Connection` обоим
репозиториям, поэтому статус и дружеская связь сохраняются вместе.

`FriendRequestsIntegrationTest` запускает настоящий `Main` отдельным Java-процессом
и проверяет взаимодействие всех трёх модулей через HTTP. Приложение само
применяет миграции V001, V100, V101 и V200 в отдельной тестовой схеме.

## Внешние ключи и порядок миграций

`V101__add_friend_request_user_foreign_keys.sql` добавляет ссылки
`friend_requests.sender_id` и `friend_requests.recipient_id` на `users(id)`.
Ограничения проверяют как новые изменения, так и уже сохранённые заявки.
Удаление пользователя, на которого ссылается заявка, запрещено; история
заявок не удаляется каскадом.

Номера участников закреплены диапазонами, поэтому новая V101 может появиться
после установленной V200. В общем `DatabaseMigrator` включён
`outOfOrder(true)`: на новой схеме порядок будет V001 → V100 → V101 → V200,
а на существующей схеме с V200 дополнительно выполнится V101. Старые
миграции не выполняются заново, их файлы остаются неизменными.

Если в старой базе есть заявки с отсутствующими участниками, добавление
ограничений завершается ошибкой и откатывается целиком. Такие данные нужно
проверить отдельно: миграция сама их не удаляет и не исправляет.

## Идентификация

Во всех запросах обязателен заголовок:

```http
X-User-Id: 1000
```

Сервис проверяет существование этого пользователя. Отправитель заявки
определяется по заголовку. Входящие возвращаются только для этого пользователя.

## Отправить заявку

```http
POST /friend-requests
Content-Type: application/json
X-User-Id: 1000

{"recipientId":2000}
```

Принимается один JSON-объект с единственным полем `recipientId`.
Поле обязательно, не допускает `null`, строки, дроби и значения за
пределами `long`. Максимальный размер тела — 1 MiB. Лишние JSON-значения
после объекта отклоняются.

Пример ответа:

```json
{"id":1,"senderId":1000,"recipientId":2000,"status":"pending"}
```

Повторная отправка открытой заявки возвращает её прежний ID.
Встречная открытая заявка и действующая дружба приводят к HTTP 409.
Отправка самому себе запрещена. После отклонения можно создать новую
заявку с новым ID; старая запись сохраняется.

```bash
curl -i http://localhost:8080/friend-requests \
  -H 'X-User-Id: 1000' \
  -H 'Content-Type: application/json' \
  -d '{"recipientId":2000}'
```

Замените ID в примерах идентификаторами зарегистрированных пользователей.

## Получить входящие

```http
GET /friend-requests/incoming
X-User-Id: 2000
```

```json
[{"id":1,"senderId":1000,"recipientId":2000,"status":"pending"}]
```

Возвращаются только открытые входящие заявки. При их отсутствии ответ — `[]`.

```bash
curl -i http://localhost:8080/friend-requests/incoming -H 'X-User-Id: 2000'
```

## Принять или отклонить

```http
POST /friend-requests/1/accept
X-User-Id: 2000
```

```json
{"id":1,"senderId":1000,"recipientId":2000,"status":"accepted"}
```

Для отклонения используется `POST /friend-requests/1/reject`, ответ содержит
`"status":"rejected"`. Тело запроса и Content-Type для этих операций не требуются.

```bash
curl -i -X POST http://localhost:8080/friend-requests/1/accept -H 'X-User-Id: 2000'
curl -i -X POST http://localhost:8080/friend-requests/2/reject -H 'X-User-Id: 2000'
```

В примерах используются разные открытые заявки. Решение принимает только
получатель. Повторение того же решения возвращает 200, противоположное
решение — 409. Повторное принятие старой заявки не восстанавливает удалённую дружбу.

## Ошибки

Единый формат:

```json
{"error":{"code":"NOT_REQUEST_RECIPIENT","message":"User 3000 is not the recipient of request 1"}}
```

| HTTP | Коды ошибок |
|---|---|
| 400 | `RECIPIENT_ID_REQUIRED`, `INVALID_RECIPIENT_ID`, `SELF_REQUEST`, `INVALID_REQUEST_ID` |
| 400 | `INVALID_CONTENT_TYPE`, `EMPTY_REQUEST_BODY`, `INVALID_JSON`, `INVALID_REQUEST_BODY`, `REQUEST_BODY_TOO_LARGE` |
| 401 | `USER_ID_REQUIRED`, `CURRENT_USER_NOT_FOUND` |
| 403 | `NOT_REQUEST_RECIPIENT` |
| 404 | `RECIPIENT_NOT_FOUND`, `REQUEST_NOT_FOUND` |
| 409 | `ALREADY_FRIENDS`, `REVERSE_REQUEST_EXISTS`, `DECISION_CONFLICT` |
| 500 | `INTERNAL_SERVER_ERROR` |

Внутренние ошибки БД возвращаются с безопасным сообщением. Если создание
дружбы завершилось ошибкой, изменение статуса заявки откатывается вместе с ней.

## Проверка

```bash
docker compose up -d db
mvn test
```

Параметры тестовой PostgreSQL задаются через `TEST_DB_URL`, `TEST_DB_USERNAME`,
`TEST_DB_PASSWORD`. По умолчанию используются настройки локального Compose;
для логина и пароля также учитываются `DB_USERNAME` и `DB_PASSWORD`.
Каждый интеграционный тестовый класс использует собственные таблицы или
схему. HTTP-тесты удаляют свою схему после выполнения.

Для запуска только проверок общей сборки:

```bash
mvn -Dtest=FriendRequestsIntegrationTest test
```

Проверяются регистрация с приглашением, отправка и принятие заявки, оба
списка друзей, повторное удаление и повторное принятие без восстановления
дружбы, сохранение реферальной связи, отклонение с новой заявкой,
проверки пользователей и прав, сохранение данных после перезапуска приложения.

`FriendRequestMigrationTest` отдельно проверяет внешние ключи, обновление
схемы с уже применённой V200, сохранение существующих пользователей,
приглашений, заявок и дружбы, повторный запуск мигратора и полный откат
при некорректных старых данных.
