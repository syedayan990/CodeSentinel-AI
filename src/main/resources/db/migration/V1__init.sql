CREATE
EXTENSION IF NOT EXISTS vector;

CREATE TABLE users
(
    id         BIGSERIAL PRIMARY KEY,
    github_id  BIGINT       NOT NULL UNIQUE,
    login      VARCHAR(100) NOT NULL,
    name       VARCHAR(255),
    email      VARCHAR(255),
    avatar_url TEXT,
    role       VARCHAR(20)  NOT NULL DEFAULT 'USER',
    created_at TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT chk_users_role CHECK (role IN ('USER', 'ADMIN'))
);