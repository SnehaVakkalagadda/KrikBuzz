# ARCHITECTURE.md — Krikbuzz Live

Architecture reference derived from the actual codebase (`src/main/java/com/krikbuzz`, `src/main/resources/db/migration/V1..V4`, `frontend/`, `scripts/`).

---

## 1. System Architecture

```mermaid
flowchart LR
    User["Browser / Mobile PWA\n(360px to Desktop)"] -->|HTTPS REST + Bearer JWT| App["Spring Boot 3.5.5\n(Java 21, 512 MB Docker)"]
    User -->|WSS /ws?matchId&since| App
    Load["scripts/load-test.mjs\n(50 Node 22 WS clients)"] -->|WSS + GET /api/time| App
    Uptime["UptimeRobot\n(5-min HEAD ping)"] -->|/api/health| App

    App -->|JdbcTemplate\nHikari max 5| PG["Supabase PostgreSQL\n(eu-west-1, session pooler:5432)"]
    App -.->|Budgeted HTTPS\nPrimary| Gemini["Gemini API\n(gemini-3.5-flash-lite)"]
    App -.->|Fallback on 429/err| Groq["Groq API\n(openai/gpt-oss-20b)"]
```

### Why Each Part Exists
- **Single Spring Boot Container (`Dockerfile`)**: Serves both the REST/WebSocket backend and the built React + Vite static bundle (`src/main/resources/static/`), giving one origin with zero CORS setup and staying within Render's free 512 MB RAM tier (`-XX:MaxRAMPercentage=65.0 -XX:+UseSerialGC -Xss256k`).
- **Supabase PostgreSQL (`DB_SCHEMA` isolated)**: `dev` locally, `live` on Render, `test` in embedded PostgreSQL 16.4 tests. Stores authoritative match state, monotonic ball history, predictions, chat, daily AI budgets, commentary library, innings summaries, and the simulator lease row.
- **Plain WebSocket (`WebSocketHandler`)**: Low-overhead real-time broadcast at `/ws` allowing any origin, with custom replay buffering, backpressure, and slow-client isolation.
- **Dual-Provider AI (`LlmClient`)**: Primary Gemini 3.5 Flash-Lite (`thinkingLevel: MINIMAL`) with automatic Groq fallback (`openai/gpt-oss-20b`) gated by atomic daily DB budgets and safe server-template fallbacks.
- **UptimeRobot**: Prevents Render's free web service from sleeping between visits using `HEAD /api/health` every 5 minutes.

---

## 2. Data Model (Exact Flyway Schema `V1`–`V4`)

```mermaid
erDiagram
    app_users {
        BIGSERIAL id PK
        VARCHAR_255 email UK "UNIQUE NOT NULL"
        VARCHAR_255 password_hash
        VARCHAR_120 name
        VARCHAR_20 role "CHECK fan | admin"
        TIMESTAMPTZ created_at
    }

    matches {
        VARCHAR_64 id PK "e.g. demo"
        VARCHAR_200 title
        VARCHAR_20 status
        VARCHAR_100 team_a
        VARCHAR_100 team_b
        INT game_no
        INT innings
        BIGINT seq "monotonic forever"
        INT runs
        INT wickets
        INT legal_balls
        INT target "NULL in innings 1"
        VARCHAR_100 batting_team
        VARCHAR_100 bowling_team
        VARCHAR_100 striker
        VARCHAR_100 non_striker
        VARCHAR_100 current_bowler
        VARCHAR_100 previous_bowler
        TEXT state_json
        TIMESTAMPTZ updated_at
    }

    balls {
        BIGSERIAL id PK
        VARCHAR_64 match_id FK "REFERENCES matches"
        BIGINT seq "UNIQUE (match_id, seq)"
        INT game_no
        INT innings
        INT over_no "1-based"
        INT ball_in_over "0..6"
        BOOLEAN is_legal
        VARCHAR_100 batter
        VARCHAR_100 bowler
        INT runs
        INT extras
        VARCHAR_20 extra_type
        BOOLEAN wicket
        VARCHAR_32 wicket_type
        VARCHAR_100 dismissed_batter
        INT score_runs
        INT score_wickets
        VARCHAR_10 score_overs
        DOUBLE score_run_rate
        INT score_target
        TEXT commentary
        VARCHAR_20 commentary_source "ai_live | ai_library | template"
        TIMESTAMPTZ created_at
    }

    simulator_lease {
        VARCHAR_64 lease_name PK "demo-simulator"
        VARCHAR_128 holder_id
        TIMESTAMPTZ expires_at
        TIMESTAMPTZ updated_at
    }

    predictions {
        BIGSERIAL id PK
        BIGINT user_id FK "REFERENCES app_users"
        VARCHAR_64 match_id FK "REFERENCES matches"
        INT game_no
        INT innings "CHECK 1 | 2"
        INT over_no "CHECK 1..20"
        VARCHAR_10 bucket "CHECK 0-5 | 6-10 | 11+"
        VARCHAR_20 status "pending | scored | void"
        INT actual_runs
        VARCHAR_10 actual_bucket
        INT points
        TIMESTAMPTZ created_at
        TIMESTAMPTZ scored_at
    }

    chat_messages {
        BIGSERIAL id PK
        VARCHAR_64 match_id FK "REFERENCES matches"
        BIGINT user_id FK "REFERENCES app_users"
        VARCHAR_120 user_name
        VARCHAR_300 text
        TIMESTAMPTZ created_at
    }

    ai_usage_daily {
        DATE usage_date PK
        VARCHAR_32 feature PK "chat|ask|commentary|summary"
        INT request_count
    }

    commentary_library {
        BIGSERIAL id PK
        VARCHAR_40 situation
        TEXT template_text
        VARCHAR_20 source
        TIMESTAMPTZ created_at
    }

    innings_summaries {
        BIGSERIAL id PK
        VARCHAR_64 match_id FK "REFERENCES matches"
        INT game_no
        INT innings "CHECK 1 | 2"
        VARCHAR_100 batting_team
        INT runs
        INT wickets
        VARCHAR_10 overs
        TEXT highlights_json
        VARCHAR_20 source "ai_live | template"
        TIMESTAMPTZ created_at
    }

    matches ||--o{ balls : "has"
    app_users ||--o{ predictions : "places"
    matches ||--o{ predictions : "tracks"
    matches ||--o{ chat_messages : "contains"
    app_users ||--o{ chat_messages : "sends"
    matches ||--o{ innings_summaries : "summarizes"
```

### Unique Constraints & Indexes
- `app_users`: `UNIQUE (email)`.
- `balls`: `CONSTRAINT uq_balls_match_seq UNIQUE (match_id, seq)`; indexes `idx_balls_match_seq (match_id, seq)`, `idx_balls_match_game_innings_over (match_id, game_no, innings, over_no)`, `idx_balls_created_at (created_at)`.
- `predictions`: `CONSTRAINT uq_prediction_user_over UNIQUE (user_id, match_id, game_no, innings, over_no)`; indexes `idx_predictions_match_over_status (match_id, game_no, innings, over_no, status)`, `idx_predictions_match_user (match_id, user_id, created_at DESC)`.
- `chat_messages`: `idx_chat_messages_match_created (match_id, created_at DESC, id DESC)`.
- `ai_usage_daily`: composite `PRIMARY KEY (usage_date, feature)`.
- `commentary_library`: `idx_commentary_library_situation (situation)`.
- `innings_summaries`: `CONSTRAINT uq_innings_summary UNIQUE (match_id, game_no, innings)`; `idx_innings_summaries_match_created (match_id, created_at DESC, id DESC)`.

---

## 3. Core Flows

### A. Ball Broadcast (Atomic Commit + Strict Order)
```mermaid
sequenceDiagram
    participant T as MatchSimulatorScheduler / Admin
    participant MS as MatchService
    participant DB as PostgreSQL
    participant Hub as MatchWebSocketHub
    participant CS as ClientSession

    T->>DB: tryAcquireLease("demo-simulator")
    alt Lease just acquired
        T->>MS: pollAndBroadcastSince(lastSeenSeq)
    end
    T->>MS: bowlOneBall("demo")
    MS->>MS: Lock matchLock
    MS->>DB: SELECT ... FOR UPDATE + INSERT ball (ai_library decorated) + UPDATE matches (COMMIT)
    MS->>MS: Append step to FIFO pending queue
    MS->>MS: Unlock matchLock
    MS->>MS: Lock broadcastLock, catch up any DB gap, dispatch in seq order
    MS->>Hub: onBallCommittedWithContext(ball, batterRuns, batterBalls)
    Hub->>CS: onLiveBall(seq, json) (non-blocking enqueue)
```

### B. Reconnect Replay (Gap-Free, Bounded Memory, Lock-Free I/O)
```mermaid
sequenceDiagram
    participant C as Client
    participant H as MatchWebSocketHub
    participant CS as ClientSession
    participant DB as PostgreSQL

    C->>H: Connect /ws?matchId=demo&since=S
    H->>CS: Register (buffering=true)
    par Incoming live balls
        CS->>CS: Buffer up to 128 (or set dirtyDuringReplay=true)
    and Paged DB replay on replayPool
        loop Pages of 200
            H->>DB: findBallsSincePaged(demo, cursor, 200)
            H->>CS: sendReplayBall() under sendLock
        end
    end
    H->>CS: tryFinishReplay(cursor) (copies liveBuffer, releases replayLock BEFORE socket I/O)
    CS-->>C: Sends buffered live balls outside replayLock
    H->>CS: Set buffering=false (LIVE)
```

### C. Prediction Locking & Scoring
1. `PredictionService.placePrediction()` acquires the **same** `MatchLockRegistry` lock and Postgres `SELECT ... FOR UPDATE` row lock as `MatchService.bowlOneBall()`.
2. Default `gameNo` is the current game (so innings 1 overs during innings 2 return `409 over_locked`); passing `gameNo = current + 1` targets the next game.
3. First delivery (even a wide) sets `state.overHasStarted = true`, locking that over immediately.
4. Unique constraint `(user_id, match_id, game_no, innings, over_no)` guarantees duplicate concurrent requests yield exactly one `201` and `409` for the rest.
5. `onOverCompleted()` scores pending rows (`10`/`3`/`0`) and voids unplayed overs if the innings ended early. A repeatable 30-second startup/scheduled sweep (`reconcilePendingPredictions()`) catches any orphaned rows after a crash.

### D. Chat Moderation Pipeline
`Login (JWT)` → `Length 1–300 (400)` → `Rolling Rate Limit: 5 / 10s (429)` → `Normalization + Whole-Word / Single-Letter-Run / Masked (f**k) Blocklist (422)` → `Optional 2.5s LLM JSON Classifier (never caches UNAVAILABLE/timeouts)` → `Save to chat_messages` → `WS chat broadcast`. Rendered strictly as plain text in React (no `dangerouslySetInnerHTML`).

### E. Ask the Match Pipeline
1. Word-boundary `\b` out-of-scope check (`bet`/`rain` blocked; `between`/`better`/`drain` allowed).
2. Player-specific check first (full squad name or unambiguous first name, e.g., `"Kabir"` → `"Kabir Deshmukh"`).
3. Team name check (`Deccan Hawks`/`Coastal Sharks`, full or short) and generic `"the bowlers"` check.
4. Unknown named player polite refusal (never returns a different stat).
5. General local intent rules (`most_sixes`/`most_fours` name the player).
6. Optional LLM fallback returning **only** allowlisted intent JSON; Java runs fixed parameterized queries/state lookups and formats the final answer with a server template.

---

## 4. Trade-Offs Table

| Choice | Alternative | Why | Downside |
| --- | --- | --- | --- |
| Plain `WebSocketHandler` | STOMP / SockJS | Minimal framing overhead, full control over replay buffering, lock-free `tryFinishReplay`, and per-client queues. | Manual heartbeat, reconnect, and message routing code. |
| Spring `JdbcTemplate` | JPA / Hibernate | Explicit minimal SQL per ball on a Hikari pool of max 5; lower heap overhead on 512 MB RAM. | Slightly more SQL mapping boilerplate. |
| Single instance + DB lease | Redis pub/sub (G1) | Zero extra paid/managed service; `simulator_lease` + polling handles overlapping Render deploys cleanly. | Does not horizontally fan out live WebSockets across many active nodes. |
| AI line library + selective `ai_live` | LLM call per ball | A ball every 2.5s = 34,560/day vs ~450 Gemini/day free tier; 4 batched startup calls seed 160 varied lines at <0.01 ms per ball. | Ordinary deliveries recycle 10 templates per situation instead of unique text. |
| 48-hour ball retention | Keep forever | Protects Supabase free storage limits; deletes only finished games (`game_no < current_game_no`). | Older finished-game ball logs disappear after 48 hours. |
| Render Free + Supabase Free | Paid VM / managed cluster | Meets zero-cost requirement with no payment card. | 512 MB RAM, 0.1 vCPU, cold-start sleep risk (mitigated via UptimeRobot). |

---

## 5. What Breaks First at 100,000 Fans & How to Fix It

1. **Single JVM WebSocket fanout & 0.1 vCPU**: One container saturates CPU, memory, and file descriptors long before 100k concurrent sockets.
   - *Fix*: Run a fleet of stateless WebSocket gateway nodes behind an L4/L7 load balancer.
2. **Cross-node broadcast & DB polling**: Polling Postgres from dozens of gateway nodes overloads connections.
   - *Fix*: Introduce Redis Pub/Sub, NATS, or Kafka as the fanout bus so the single simulator publishes once and every gateway fans out to its local sockets.
3. **Reconnect replay storms**: If a brief blip causes 10,000 clients to reconnect with `?since=S`, Postgres read queries spike.
   - *Fix*: Keep the last N hundred serialized ball JSON payloads in an in-memory ring buffer or Redis sorted set on each gateway/edge, hitting Postgres only for older gaps.
4. **PostgreSQL connection pressure**: Move read endpoints (`/scorecard`, `/leaderboard`, `/balls`) to read replicas or short-TTL edge caches; use PgBouncer/transaction pooling for stateless API reads while keeping dedicated session connections for advisory/row locks.
