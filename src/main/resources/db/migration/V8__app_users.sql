-- Milestone 1: Persistent application users backed by Cloudflare Zero Trust Access or local dev fallback

CREATE TABLE IF NOT EXISTS app_users (
    user_id       VARCHAR(64) PRIMARY KEY,
    email         VARCHAR(255) NOT NULL UNIQUE,
    display_name  VARCHAR(128) NOT NULL,
    role          VARCHAR(16) NOT NULL DEFAULT 'USER',
    created_at    TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    last_seen_at  TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

INSERT INTO app_users (user_id, email, display_name, role)
VALUES ('local-admin', 'local-admin@localhost', 'Local Admin', 'ADMIN')
ON CONFLICT (user_id) DO NOTHING;
