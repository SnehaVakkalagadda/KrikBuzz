CREATE TABLE IF NOT EXISTS chat_messages (
    id BIGSERIAL PRIMARY KEY,
    match_id VARCHAR(64) NOT NULL REFERENCES matches(id) ON DELETE CASCADE,
    user_id BIGINT NOT NULL REFERENCES app_users(id) ON DELETE CASCADE,
    user_name VARCHAR(120) NOT NULL,
    text VARCHAR(300) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_chat_messages_match_created
    ON chat_messages (match_id, created_at DESC, id DESC);

CREATE TABLE IF NOT EXISTS ai_usage_daily (
    usage_date DATE NOT NULL,
    feature VARCHAR(32) NOT NULL,
    request_count INT NOT NULL DEFAULT 0,
    PRIMARY KEY (usage_date, feature)
);

CREATE TABLE IF NOT EXISTS commentary_library (
    id BIGSERIAL PRIMARY KEY,
    situation VARCHAR(40) NOT NULL,
    template_text TEXT NOT NULL,
    source VARCHAR(20) NOT NULL DEFAULT 'ai_library',
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_commentary_library_situation
    ON commentary_library (situation);
