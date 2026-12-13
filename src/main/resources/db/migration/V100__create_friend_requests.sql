-- Заявки в друзья.
CREATE TABLE friend_requests (
    id           BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    sender_id    BIGINT      NOT NULL,
    recipient_id BIGINT      NOT NULL,
    status       VARCHAR(20) NOT NULL,
    CONSTRAINT friend_requests_status_check
        CHECK (status IN ('PENDING', 'ACCEPTED', 'REJECTED')),
    CONSTRAINT friend_requests_not_self_check
        CHECK (sender_id <> recipient_id)
);
