# Пользователи и реферальные приглашения

| Запрос | Тело или заголовок | Пример успешного ответа |
|---|---|---|
| `POST /users` | `Content-Type: application/json`, тело `{"login":"alice"}` | `201 {"id":1,"login":"alice","referralCode":"a36d9495-9ee5-4970-8090-19ea7b0b0683"}` |
| `POST /users` | Та же регистрация с кодом пригласившего, например `{"login":"bob","referralCode":"a36d9495-9ee5-4970-8090-19ea7b0b0683"}` | `201`, ID, логин и собственный код нового пользователя |
| `GET /users/me/referral-code` | `X-User-Id: 1` | `200 {"login":"bob","referralCode":"a36d9495-9ee5-4970-8090-19ea7b0b0683"}` |
| `GET /users/me/invitees` | `X-User-Id: 1` | `200 {"invitees":[{"id":2,"login":"bob"},{"id":3,"login":"carol"}],"totalCount":2}` |

Каждый успешный POST создаёт нового пользователя. PostgreSQL присваивает ему постоянный уникальный UUID. По этому коду могут зарегистрироваться несколько человек. Список содержит только прямых приглашённых в порядке возрастания ID. Ответ включает `totalCount` — общее число записей в `invitees`; для пользователя без приглашённых возвращаются пустой массив и `totalCount: 0`.

Ошибочный или неизвестный код возвращает `400 INVALID_REFERRAL_CODE`. Регистрация при этом откатывается. Для GET отсутствующий или нечисловой заголовок даёт `401 USER_ID_REQUIRED`, неизвестный ID — `401 CURRENT_USER_NOT_FOUND`. Формат ошибки — `{"error":{"code":"...","message":"..."}}`.

## Контракт для модулей заявок и дружбы

Внешние ключи ссылаются на `users(id)`, тип `BIGINT` в PostgreSQL и `Long` в Java. Миграция `V001__create_users.sql` также добавляет `referral_code` и ссылку `invited_by` на пригласившего.

В сервис заявок передайте `new JdbcUserRepository()` как `io.hackathon.service.port.UserLookup`. Метод `boolean existsById(Connection connection, Long userId) throws SQLException` использует подключение вызывающего сервиса. Открытие, завершение и откат транзакции остаются у вызывающей стороны.

## Проверка

Из корня проекта запустите `docker compose up -d db`, затем `mvn test`. Для другой PostgreSQL задайте `TEST_DB_URL`, `TEST_DB_USERNAME` и `TEST_DB_PASSWORD`. Тесты создают и удаляют собственную схему в указанной базе.

