CREATE TABLE oauth_tokens
(
    id          BIGSERIAL PRIMARY KEY,
    user_id     BIGINT      NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    provider    VARCHAR(30) NOT NULL,
    ciphertext  BYTEA       NOT NULL,
    iv          BYTEA       NOT NULL,
    key_version INT         NOT NULL,
    scopes      TEXT,
    expires_at  TIMESTAMPTZ,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uq_oauth_tokens_user_provider UNIQUE (user_id, provider)
);

CREATE TABLE repos
(
    id               BIGSERIAL PRIMARY KEY,
    user_id          BIGINT       NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    github_repo_id   BIGINT       NOT NULL,
    full_name        VARCHAR(200) NOT NULL,
    default_branch   VARCHAR(100) NOT NULL,
    is_private       BOOLEAN      NOT NULL,
    status           VARCHAR(20)  NOT NULL DEFAULT 'CONNECTED',
    last_indexed_sha VARCHAR(40),
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT uq_repos_user_github_repo UNIQUE (user_id, github_repo_id),
    CONSTRAINT chk_repos_status CHECK (status IN ('CONNECTED', 'INDEXING', 'READY', 'FAILED'))
);

CREATE INDEX idx_repos_user_id ON repos (user_id);