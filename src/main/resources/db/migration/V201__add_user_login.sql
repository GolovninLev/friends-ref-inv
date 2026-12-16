ALTER TABLE users ADD COLUMN IF NOT EXISTS login VARCHAR(100);

UPDATE users SET login = 'legacy-' || id WHERE login IS NULL;

ALTER TABLE users ALTER COLUMN login SET NOT NULL;
CREATE UNIQUE INDEX IF NOT EXISTS users_login_unique_idx ON users (login);
