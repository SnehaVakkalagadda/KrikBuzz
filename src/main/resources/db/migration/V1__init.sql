CREATE TABLE IF NOT EXISTS app_users (
    id BIGSERIAL PRIMARY KEY,
    email VARCHAR(255) NOT NULL UNIQUE,
    password_hash VARCHAR(255) NOT NULL,
    name VARCHAR(120) NOT NULL,
    role VARCHAR(20) NOT NULL CHECK (role IN ('fan', 'admin')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS matches (
    id VARCHAR(64) PRIMARY KEY,
    title VARCHAR(200) NOT NULL,
    status VARCHAR(20) NOT NULL,
    team_a VARCHAR(100) NOT NULL,
    team_b VARCHAR(100) NOT NULL,
    game_no INT NOT NULL DEFAULT 1,
    innings INT NOT NULL DEFAULT 1,
    seq BIGINT NOT NULL DEFAULT 0,
    runs INT NOT NULL DEFAULT 0,
    wickets INT NOT NULL DEFAULT 0,
    legal_balls INT NOT NULL DEFAULT 0,
    target INT,
    batting_team VARCHAR(100) NOT NULL,
    bowling_team VARCHAR(100) NOT NULL,
    striker VARCHAR(100),
    non_striker VARCHAR(100),
    current_bowler VARCHAR(100),
    previous_bowler VARCHAR(100),
    state_json TEXT NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS balls (
    id BIGSERIAL PRIMARY KEY,
    match_id VARCHAR(64) NOT NULL REFERENCES matches(id) ON DELETE CASCADE,
    seq BIGINT NOT NULL,
    game_no INT NOT NULL,
    innings INT NOT NULL,
    over_no INT NOT NULL,
    ball_in_over INT NOT NULL,
    is_legal BOOLEAN NOT NULL,
    batter VARCHAR(100) NOT NULL,
    bowler VARCHAR(100) NOT NULL,
    runs INT NOT NULL,
    extras INT NOT NULL DEFAULT 0,
    extra_type VARCHAR(20),
    wicket BOOLEAN NOT NULL DEFAULT FALSE,
    wicket_type VARCHAR(32),
    dismissed_batter VARCHAR(100),
    score_runs INT NOT NULL,
    score_wickets INT NOT NULL,
    score_overs VARCHAR(10) NOT NULL,
    score_run_rate DOUBLE PRECISION NOT NULL,
    score_target INT,
    commentary TEXT NOT NULL,
    commentary_source VARCHAR(20) NOT NULL DEFAULT 'template',
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_balls_match_seq UNIQUE (match_id, seq)
);

CREATE INDEX IF NOT EXISTS idx_balls_match_seq ON balls (match_id, seq);
CREATE INDEX IF NOT EXISTS idx_balls_match_game_innings_over ON balls (match_id, game_no, innings, over_no);
CREATE INDEX IF NOT EXISTS idx_balls_created_at ON balls (created_at);

CREATE TABLE IF NOT EXISTS simulator_lease (
    lease_name VARCHAR(64) PRIMARY KEY,
    holder_id VARCHAR(128) NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
