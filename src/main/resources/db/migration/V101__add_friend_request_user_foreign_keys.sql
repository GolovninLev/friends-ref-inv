-- Участники заявки должны существовать в таблице пользователей.
-- Существующие заявки проверяются при добавлении обоих ограничений.
ALTER TABLE friend_requests
    ADD CONSTRAINT friend_requests_sender_fk
        FOREIGN KEY (sender_id) REFERENCES users (id),
    ADD CONSTRAINT friend_requests_recipient_fk
        FOREIGN KEY (recipient_id) REFERENCES users (id);
