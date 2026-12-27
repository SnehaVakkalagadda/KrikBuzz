CREATE TABLE IF NOT EXISTS predictions (
    id BIGSERIAL PRIMARY KEY,
    user_id BIGINT NOT NULL REFERENCES app_users(id) ON DELETE CASCADE,
    match_id VARCHAR(64) NOT NULL REFERENCES matches(id) ON DELETE CASCADE,
    game_no INT NOT NULL,
    innings INT NOT NULL CHECK (innings IN (1, 2)),
    over_no INT NOT NULL CHECK (over_no BETWEEN 1 AND 20),
    bucket VARCHAR(10) NOT NULL CHECK (bucket IN ('0-5', '6-10', '11+')),
    status VARCHAR(20) NOT NULL DEFAULT 'pending' CHECK (status IN ('pending', 'scored', 'void')),
    actual_runs INT,
    actual_bucket VARCHAR(10),
    points INT NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    scored_at TIMESTAMPTZ,
    CONSTRAINT uq_prediction_user_over UNIQUE (user_id, match_id, game_no, innings, over_no)
);

CREATE INDEX IF NOT EXISTS idx_predictions_match_over_status
    ON predictions (match_id, game_no, innings, over_no, status);

CREATE INDEX IF NOT EXISTS idx_predictions_match_user
    ON predictions (match_id, user_id, created_at DESC);
