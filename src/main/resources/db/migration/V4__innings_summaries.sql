CREATE TABLE IF NOT EXISTS innings_summaries (
    id BIGSERIAL PRIMARY KEY,
    match_id VARCHAR(64) NOT NULL REFERENCES matches(id) ON DELETE CASCADE,
    game_no INT NOT NULL,
    innings INT NOT NULL CHECK (innings IN (1, 2)),
    batting_team VARCHAR(100) NOT NULL,
    runs INT NOT NULL,
    wickets INT NOT NULL,
    overs VARCHAR(10) NOT NULL,
    highlights_json TEXT NOT NULL,
    source VARCHAR(20) NOT NULL DEFAULT 'template',
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_innings_summary UNIQUE (match_id, game_no, innings)
);

CREATE INDEX IF NOT EXISTS idx_innings_summaries_match_created
    ON innings_summaries (match_id, created_at DESC, id DESC);
