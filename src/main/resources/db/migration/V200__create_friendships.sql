-- Дружеские связи. Одна запись на пару: user_id_low < user_id_high.
CREATE TABLE friendships (
    id           BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id_low  BIGINT      NOT NULL REFERENCES users (id),
    user_id_high BIGINT      NOT NULL REFERENCES users (id),
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT friendships_pair_check
        CHECK (user_id_low < user_id_high),
    CONSTRAINT friendships_pair_unique
        UNIQUE (user_id_low, user_id_high)
);

CREATE INDEX friendships_user_id_high_idx ON friendships (user_id_high);
