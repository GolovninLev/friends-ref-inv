CREATE TABLE users (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    login VARCHAR(100) NOT NULL UNIQUE,
    referral_code UUID NOT NULL UNIQUE DEFAULT gen_random_uuid(),
    invited_by BIGINT REFERENCES users(id),
    CHECK (invited_by <> id)
);

CREATE INDEX users_invited_by_id_idx ON users (invited_by, id)
    WHERE invited_by IS NOT NULL;
