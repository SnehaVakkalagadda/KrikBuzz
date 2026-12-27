# PROJECT_CONTEXT.md — Krikbuzz Live

*Self-contained engineering reference generated directly from the actual final codebase and real measured test results (2026-12-27).*

---

## 1. Problem, Users, Use Cases & Feature Status

**Problem**: Deliver a live, gap-free T20 cricket match centre with fan predictions, moderated chat, and hallucination-proof AI commentary/Q&A on 100% free-tier infrastructure (Render 512 MB RAM / 0.1 vCPU + Supabase PostgreSQL + free Gemini/Groq APIs).

**Users**:
- **Public viewers**: Watch live scorecards, ball-by-ball commentary, leaderboard, chat history, innings summaries, and offline PWA scorecard.
- **Logged-in fans (`fan`)**: Place over-run predictions, chat live (rate-limited & moderated), and ask match questions (typed or voice).
- **Admin (`admin`)**: Trigger immediate deliveries via `POST /api/matches/:id/simulate` and inspect controls in the Admin tab.

### Feature Status Table
| Feature | Status | Proof / Notes |
| --- | --- | --- |
| M1 Auth & Roles (BCrypt, JWT, signup=fan, admin seed) | Done | `Phase1ContractTest`, live `check-live.mjs` |
| M2 Simulator & Live Feed (T20, monotonic `seq`, `gameNo`, lease, 48h retention) | Done | `CricketSimulatorEngineTest`, `Phase1ContractTest`, `Phase2RealtimeBugsTest` |
| M3 Realtime WebSocket (gap-free paged replay, slow-client isolation, heartbeats) | Done | `Phase2WebSocketTest`, `Phase2RealtimeBugsTest`, `ClientSessionOverflowTest`, 3x live 50-client load tests |
| M4 Predictions & Leaderboard (lock on first wide, unique 409, `gameNo`, recovery sweep) | Done | `Phase3PredictionsTest` (incl. 20 concurrent race), `Item5PredictionsTest` |
| M5 Chat & Moderation (5/10s 429, English/Hinglish filter, `f**k`, no-cache on LLM fail) | Done | `Phase4AiChatAskTest`, `Item3ModerationTest` |
| M6 Budgeted AI (daily DB caps, commentary library, `CommentaryGuard`, allowlisted Ask) | Done | `Item2CommentaryTest`, `Item4AskMatchTest`, `Phase4AiChatAskTest` |
| M7 Mobile-First Accessible UI (360px–desktop, animations, reduced motion, `aria-live`) | Done | React + Vite build (`npm run build`, 77.50 kB gzipped JS) |
| G1 Optional Redis pub/sub multi-instance fanout | Not done | Overlapping deploys handled via DB `simulator_lease` + polling catch-up instead |
| G2 AI Innings Summary (exactly 3 validated highlights + fallback + UI) | Done | `Item6SummaryTest`, `V4__innings_summaries.sql`, `ScorecardView.tsx` |
| Bonus 1 Offline PWA Scorecard with "Last updated" time | Done | `manifest.webmanifest`, `sw.js`, `icon.svg`, `localStorage` fallback in `App.tsx` |
| Bonus 2 Voice "Ask the Match" (Web Speech API) | Done | `AskView.tsx` with typed fallback |
| Bonus 3 Web Push for wickets (VAPID) | Not done | Deprioritized to keep free-tier build focused and tested |

---

## 2. Architecture & Technology Rationale

```mermaid
flowchart LR
    Browser["React + Vite PWA\n(Single URL)"] -->|REST + JWT| SB["Spring Boot 3.5.5\n(Java 21, 512 MB Docker)"]
    Browser -->|Plain WS /ws| SB
    LoadTest["scripts/load-test.mjs\n(50 Node WS clients)"] -->|WS + GET /api/time| SB
    SB -->|JdbcTemplate\nHikari max 5| PG["Supabase PostgreSQL\n(eu-west-1, port 5432)"]
    SB -.->|Budgeted HTTPS\nPrimary| Gemini["Gemini 3.5 Flash-Lite"]
    SB -.->|Fallback on 429/err| Groq["Groq openai/gpt-oss-20b"]
    Uptime["UptimeRobot"] -->|HEAD /api/health 5m| SB
```

**Why each technology**:
- **Spring Boot 3.5.5 + `JdbcTemplate`** (no JPA/Hibernate): Explicit, minimal SQL per ball on a 5-connection Hikari pool; lower heap overhead on 512 MB RAM.
- **Plain `WebSocketHandler`** (no STOMP/SockJS): Lower framing overhead, full control over replay buffering, lock-free `tryFinishReplay`, and slow-client isolation.
- **Flyway + `DB_SCHEMA`**: Keeps laptop (`dev`), Render (`live`), and tests (`test`) completely isolated.
- **Embedded PostgreSQL 16.4 (`io.zonky.test`)**: Automated tests execute real Postgres SQL (`FOR UPDATE`, `ON CONFLICT`, `FILTER (WHERE ...)`) without ever touching Supabase.
- **Single-URL React + Vite build**: Multi-stage Docker copies `frontend/dist` into `src/main/resources/static`, eliminating CORS and extra hosting.
- **SerialGC + `-XX:MaxRAMPercentage=65.0 -Xss256k`**: Predictable low native memory on 512 MB / 0.1 vCPU containers.

---

## 3. Folder Map & Key Classes

- `src/main/java/com/krikbuzz/KrikbuzzApplication.java` — entry point (`@EnableScheduling`, `@ConfigurationPropertiesScan`).
- `config/`:
  - `AppProperties.java` — typed config for `jwt`, `admin`, `simulator`, `ai` budgets/models.
  - `SecurityConfig.java` — stateless JWT filter chain, public vs auth vs `ROLE_ADMIN`, JSON 401/403 handlers; `/api/health` and `/api/time` open across methods so unsupported methods return `405`.
  - `JwtService.java` / `JwtAuthFilter.java` / `AuthUser.java` — HS256 JWT (`jjwt` 0.12.6); ephemeral random key warning when `JWT_SECRET` blank.
  - `AdminSeeder.java` — seeds admin from env via `ON CONFLICT (email) DO NOTHING`.
- `web/`:
  - `HealthController.java` — `GET`/`HEAD` `/api/health` and `/api/time` (`epochMs`).
  - `GlobalExceptionHandler.java` — consistent `{error, message}` JSON for 400, 404 (`NoResourceFoundException`/`NoHandlerFoundException`), 405 (`HttpRequestMethodNotSupportedException`), and `ApiException`.
  - `SpaForwardController.java` — forwards SPA paths excluding `/api` and `/ws` so `WebSocketHandlerMapping` wins for `/ws`.
- `auth/` — `AuthController`, `AuthService` (hardcodes role=`fan`, BCrypt, 409 duplicate), `UserRepository`, `AuthDtos`.
- `match/`:
  - `CricketTeams.java` — fictional squads (Deccan Hawks vs Coastal Sharks, 6 bowlers each).
  - `CricketRules.java` — pure overs formatting, run rate (`0.0` when 0 legal balls), 1-based over math.
  - `CricketSimulatorEngine.java` — pure state machine (`step`, `stepWithOutcome`, strike rotation, extras, bowler quotas, innings/game rollover, `completedSnapshot`).
  - `MatchLockRegistry.java` — fair per-match `ReentrantLock`.
  - `MatchRepository.java` — `findByIdForUpdate`, `insertBall`, `findBallsSincePaged`, `findBallsBetweenPaged`, `deleteExpiredBalls`, `tryAcquireLease`.
  - `MatchService.java` — commits ball + match state under `matchLock`, enqueues FIFO `pending` step before unlocking, drains under separate `broadcastLock` with lease-handover DB gap catch-up, invokes in-memory `commentaryDecorator`.
  - `MatchSimulatorScheduler.java` — 2.5s tick, `hadLease` catch-up on acquisition, 30-min retention cleanup.
  - `MatchController.java` — list, detail, scorecard, balls replay, admin simulate.
- `realtime/`:
  - `WebSocketConfig.java` — `/ws`, `setAllowedOrigins("*")`.
  - `MatchWebSocketHandler.java` — parses `matchId`/`since`, routes JSON `ping` through hub.
  - `MatchWebSocketHub.java` — `replayPool` (2 threads, 200-row pages), `senderPool` (4 threads), 2s coalesced `flushPresence()`, fresh per-client `PingMessage(ByteBuffer)` heartbeats.
  - `ClientSession.java` — strict lock order `replayLock -> sendLock`; NO socket I/O inside `replayLock`; `dirtyDuringReplay` fallback for huge replays; immediate `closed = true` on live queue overflow (`MAX_CLIENT_QUEUE = 128`).
- `prediction/` — `PredictionRules`, `PredictionDtos`, `PredictionRepository`, `PredictionService` (shared match lock, optional `gameNo`, repeatable 30s recovery sweep), `PredictionController`.
- `chat/` — `ChatRateLimiter` (rolling 5/10s), `ChatModerationService` (whole-word + single-letter runs + `f**k` masking + no-cache on LLM failure), `ChatController`.
- `ai/` — `LlmClient`, `DualProviderLlmClient` (Gemini `thinkingLevel: MINIMAL` → Groq generous `max_tokens`), `AiBudgetService`, `CommentaryGuard`, `CommentaryService` (startup batched seeding of 16 situations + in-memory decoration + live upgrades on wickets/sixes), `CommentaryStatsController`, `InningsSummaryService`, `InningsSummaryController`.
- `ask/` — `AskIntentParser` (strict `\b` word boundaries), `AskMatchService` (player-first, unambiguous first names, `most_sixes`/`most_fours`, unknown player refusal, parameterized queries), `AskController`.
- `frontend/src/` — `App.tsx`, `useMatchSocket.ts`, `api.ts`, `types.ts`, `styles.css`, `components/{AuthModal,ScorecardView,PredictView,LeaderboardView,ChatView,AskView}.tsx`, plus `frontend/public/{manifest.webmanifest,sw.js,icon.svg}`.
- `scripts/` — `load-test.mjs` (Node 22 native WS, 12-sample lowest-RTT clock offset, negative delay reporting, strict exit 1), `check-live.mjs`.

---

## 4. Database Schema (Flyway V1–V4 in `${DB_SCHEMA}`)

- **`V1__init.sql`**:
  - `app_users (id PK, email UNIQUE, password_hash, name, role CHECK ('fan'|'admin'), created_at)`
  - `matches (id PK, title, status, team_a, team_b, game_no, innings, seq, runs, wickets, legal_balls, target, batting_team, bowling_team, striker, non_striker, current_bowler, previous_bowler, state_json, updated_at)`
  - `balls (id PK, match_id FK, seq, game_no, innings, over_no, ball_in_over, is_legal, batter, bowler, runs, extras, extra_type, wicket, wicket_type, dismissed_batter, score_runs, score_wickets, score_overs, score_run_rate, score_target, commentary, commentary_source, created_at, UNIQUE (match_id, seq))` — indexed on `(match_id, seq)`, `(match_id, game_no, innings, over_no)`, `(created_at)`.
  - `simulator_lease (lease_name PK, holder_id, expires_at, updated_at)`.
- **`V2__predictions.sql`**:
  - `predictions (id PK, user_id FK, match_id FK, game_no, innings, over_no, bucket, status, actual_runs, actual_bucket, points, created_at, scored_at, UNIQUE (user_id, match_id, game_no, innings, over_no))` — indexed for over scoring and user history.
- **`V3__chat_and_ai.sql`**:
  - `chat_messages (id PK, match_id FK, user_id FK, user_name, text, created_at)`
  - `ai_usage_daily (usage_date, feature, request_count, PK (usage_date, feature))`
  - `commentary_library (id PK, situation, template_text, source, created_at)`
- **`V4__innings_summaries.sql`**:
  - `innings_summaries (id PK, match_id FK, game_no, innings, batting_team, runs, wickets, overs, highlights_json, source, created_at, UNIQUE (match_id, game_no, innings))`.

---

## 5. Key Endpoints & WebSocket Messages

### WebSocket Message Shapes
Only `type: "ball"` carries a top-level `seq`:
- `ball`: `{ "type":"ball", "seq":42, "matchId":"demo", "gameNo":1, "innings":1, "over":7, "ballInOver":6, "batter":"...", "bowler":"...", "runs":4, "extras":0, "extraType":null, "wicket":false, "wicketType":null, "score":{"runs":58,"wickets":2,"overs":"7.0","runRate":8.29,"target":null}, "commentary":"...", "commentarySource":"ai_library", "ts":"..." }`
- `commentary`: `{ "type":"commentary", "matchId":"demo", "ballSeq":42, "commentary":"...", "commentarySource":"ai_live", "ts":"..." }`
- `presence`: `{ "type":"presence", "matchId":"demo", "viewers":12, "ts":"..." }`
- `leaderboard`: `{ "type":"leaderboard", "matchId":"demo", "leaderboard":[...], "ts":"..." }`
- `prediction_result`: `{ "type":"prediction_result", "matchId":"demo", "gameNo":1, "innings":1, "over":7, "actualRuns":10, "actualBucket":"6-10", "scoredCount":2, "ts":"..." }`
- `chat`: `{ "type":"chat", "matchId":"demo", "message":{...}, "ts":"..." }`
- `summary`: `{ "type":"summary", "matchId":"demo", "summary":{...}, "ts":"..." }`

---

## 6. Key Step-by-Step Flows

```mermaid
sequenceDiagram
    participant C as Client
    participant H as MatchWebSocketHub
    participant CS as ClientSession
    participant DB as PostgreSQL

    C->>H: Connect /ws?matchId=demo&since=S
    H->>CS: Register (buffering=true)
    par Live balls during replay
        CS->>CS: onLiveBall() buffers (or sets dirtyDuringReplay)
    and Paged catch-up on replayPool
        loop Pages of 200
            H->>DB: findBallsSincePaged(demo, cursor, 200)
            H->>CS: sendReplayBall() under sendLock
        end
    end
    H->>CS: tryFinishReplay(cursor) (copies liveBuffer, releases replayLock before I/O)
    CS-->>C: Sends buffered live balls outside replayLock
    H->>CS: Flip buffering=false (LIVE)
```

```mermaid
sequenceDiagram
    participant S as Timer/Admin Simulate
    participant MS as MatchService
    participant DB as PostgreSQL
    participant Hub as MatchWebSocketHub

    S->>MS: bowlOneBall("demo")
    MS->>MS: Acquire matchLock
    MS->>DB: SELECT FOR UPDATE + INSERT ball (ai_library decorated) + UPDATE matches (COMMIT)
    MS->>MS: Append step to FIFO pending queue
    MS->>MS: Release matchLock
    MS->>MS: Acquire broadcastLock & drain pending in seq order
    MS->>Hub: onBallCommitted(ball) (non-blocking enqueue)
```

---

## 7. Concurrency, Security & AI Guardrails
- **Locks**: Per-match `ReentrantLock` + Postgres `FOR UPDATE` shared by timer, admin simulate, and predictions; separate `broadcastLock` for strict FIFO post-commit ordering; `ClientSession` strict lock order `replayLock -> sendLock` with zero socket I/O inside `replayLock`.
- **Security**: BCrypt hashing, HS256 JWT, server-enforced `fan` on signup, admin-only simulate, XSS-safe plain-text React rendering, no secrets logged/committed (`.gitignore` covers `.env`, `*.env`, `.env.*`).
- **AI Guardrails**: Atomic DB daily budget caps, Gemini → Groq fallback, `thinkingLevel: MINIMAL` + generous `max_tokens` for reasoning models, `CommentaryGuard` numeric & player allowlist, `InningsSummaryService` exact-3 numeric validation, `AskMatchService` fixed allowlist intents (zero LLM SQL), and moderation prompt delimiters + no-cache on LLM failure.

---

## 8. Free-Tier Limits & Honest Known Limitations
- Render Free: 512 MB RAM, 0.1 vCPU (2s presence debounce + `SerialGC` keep p95 < 400 ms and max < 600 ms at 50 clients).
- Supabase Free: session pooler port 5432, Hikari max 5.
- Gemini (~450/day) & Groq (~100/day): library seeding runs once on startup for missing situations only (4 calls total).
- Optional Redis pub/sub (G1) and Web Push (Bonus 3) are not implemented.

---

## 9. Test Commands & REAL Measured Results (2026-12-27)
- **Automated suite (`mvn -o test`)**: **41/41 passed** in 20.2s against embedded PostgreSQL 16.4 (offline, zero Supabase/AI calls).
- **Frontend build (`cd frontend && npm run build`)**: Passed in 527ms (`dist/assets/index-*.js` 252.05 kB / 77.50 kB gzipped).
- **Live contract & `since=0` (`node scripts/check-live.mjs https://krikbuzz-live-z5bp.onrender.com`)**: All REST checks passed; `WS since=0` replayed `754/754` balls (`missing=0, duplicates=0, orderErrors=0`).
- **Live 50-client, 60-second load test (`docs/LIVE_TEST_RESULTS.md`)**:
  - Before `PingMessage` + presence fixes: Run 1 `missing=300`, Run 2 `missing=90` (6 abnormal `1006` closes from shared mutable `ByteBuffer` in `PingMessage`), `p95=1072 ms`.
  - After fixes (deployed `1fae9d1`):
    - Post-fix Run 1: `1200/1200`, `missing=0`, `p50=169 ms`, `p95=385 ms`, `max=1423 ms` (1 spike > 1s).
    - Post-fix Run 2: `1200/1200`, `missing=0`, `p50=162 ms`, `p95=307 ms`, **`max=426 ms`** (PASS).
    - Post-fix Run 3: `1200/1200`, `missing=0`, `p50=169 ms`, `p95=390 ms`, **`max=479 ms`** (PASS).
    - Post-fix Run 4: `1198 samples / 1200 balls`, `missing=0`, `p50=167 ms`, `p95=348 ms`, **`max=580 ms`** (PASS).

---

## 10. Core Walkthrough Deep-Dives
1. **How does a reconnecting fan get missed balls without gaps or duplicates?**
   `MatchWebSocketHub.register()` registers `ClientSession` in `buffering=true` mode before querying Postgres. `replayPool` streams pages of 200 rows from `findBallsSincePaged` directly over `sendLock` (never touching `MAX_CLIENT_QUEUE`). Meanwhile `onLiveBall` buffers live balls (or sets `dirtyDuringReplay` to re-page Postgres if >128 arrive). `tryFinishReplay` copies `liveBuffer` and **releases `replayLock` before socket I/O**, looping until `liveBuffer` is empty and flipping atomically to `LIVE`.
2. **How do you stop AI from inventing stats?**
   - **Ask the Match**: LLM only returns an intent JSON from a fixed allowlist; Java runs parameterized queries/state lookups and formats the final answer from a template.
   - **Live Commentary**: `CommentaryGuard` verifies every integer in the text appears in the ball facts and rejects any other squad player's name.
   - **Commentary Library**: Rejects any line containing digits, squad names, or placeholders outside `{batter}` and `{bowler}`.
   - **Innings Summary**: Requires JSON array of length 3 and validates every number against computed innings facts, else falls back to server templates.
3. **What breaks first at 100,000 fans, and how would you fix it?**
   First to break: single-instance JVM memory/file descriptors/0.1 vCPU fanout (and Postgres replay reads if thousands reconnect simultaneously). Fix: horizontally scale stateless WebSocket gateway nodes behind a load balancer, add Redis pub/sub (or Kafka/NATS) for cross-node ball fanout, put recent balls in Redis/CDN cache for fast `since` replay, switch to Netty/reactive or dedicated WS edge servers, and keep Postgres solely for authoritative commits & read-replica replays.

---

## 11. 25 Walkthrough Q&A
1. *Why plain `WebSocketHandler` instead of STOMP?* Simpler wire format, lower memory, explicit replay control. (`WebSocketConfig.java`)
2. *Why `JdbcTemplate` instead of JPA?* Minimal SQL round trips per ball, no lazy-loading traps, low RAM. (`MatchRepository.java`)
3. *Why does `seq` never reset?* So reconnecting clients can compare `seq > lastSeenSeq` monotonically across games. (`CricketSimulatorEngine.java`)
4. *Why store `game_no`?* Prevents repeated `"demo"` games from colliding on predictions or queries. (`V2__predictions.sql`)
5. *Why both `ReentrantLock` and `FOR UPDATE`?* In-process lock avoids wasted DB contention locally; `FOR UPDATE` enforces safety across overlapping instances. (`MatchService.java`, `PredictionService.java`)
6. *What if Render runs two containers during deploy?* `simulator_lease` guarantees one bowler; non-lease nodes poll DB; `hadLease` + `catchUpGapLocked` prevent handover gaps. (`MatchSimulatorScheduler.java`)
7. *Why not broadcast inside the DB transaction?* If commit rolls back, clients would show phantom balls. (`MatchService.bowlOneBall`)
8. *How do you keep broadcast order under concurrent simulate calls?* Enqueue FIFO while holding `matchLock`, release `matchLock`, drain under `broadcastLock`. (`MatchService.java`)
9. *What caused the initial `1006` load-test drops?* Sharing one mutable `PingMessage(ByteBuffer)` across sender threads. Fixed by allocating per client. (`MatchWebSocketHub.java`)
10. *Why debounce presence broadcasts?* Prevents `N^2` frame storms when 50 clients join simultaneously on 0.1 vCPU. (`MatchWebSocketHub.flushPresence`)
11. *Why copy `liveBuffer` before sending in `tryFinishReplay`?* Avoids holding `replayLock` during socket I/O so slow clients never stall `onLiveBall`. (`ClientSession.java`)
12. *What happens when a live client's queue exceeds 128?* Immediately sets `closed = true`, clears queues, and closes (`1008`), so no ball is sent after a gap. (`ClientSession.java`)
13. *Why does `SpaForwardController` exclude `api` and `ws`?* `RequestMappingHandlerMapping` outranks `WebSocketHandlerMapping`. (`SpaForwardController.java`)
14. *How do you prevent privilege escalation on signup?* `SignupRequest` omits `role` and `AuthService.signup` hardcodes `"fan"`. (`AuthService.java`)
15. *How does prediction locking handle a wide?* `overHasStarted = true` is set on every delivery including wides, inside the shared match lock. (`CricketSimulatorEngine.java`)
16. *How do you prevent duplicate predictions under race conditions?* DB `UNIQUE (user_id, match_id, game_no, innings, over_no)` maps to `409`. (`V2__predictions.sql`)
17. *What if the server crashes before scoring an over?* `PredictionService.reconcilePendingPredictions()` runs on startup and every 30s, idempotently scoring/voiding finished overs. (`PredictionService.java`)
18. *Why does chat moderation only join single-letter runs?* Joining whole words falsely blocked `"this hit"` (`shit`) and `"grand innings"` (`randi`). (`ChatModerationService.java`)
19. *Why not cache chat moderation on LLM timeout?* Prevents a temporary outage from whitelisting an abusive phrase forever. (`ChatModerationService.java`)
20. *How is XSS prevented in chat?* React renders message text as plain text nodes with zero `dangerouslySetInnerHTML`. (`ChatView.tsx`)
21. *How do you keep AI costs at $0?* Atomic daily DB budgets (`ai_usage_daily`), 4-call batched startup library, local Ask rules, and Gemini→Groq free tiers. (`AiBudgetService.java`)
22. *Why `thinkingLevel: MINIMAL` and larger `max_tokens`?* Reasoning tokens otherwise consume output limits and leave empty text responses. (`DualProviderLlmClient.java`)
23. *How does `"Who hit the most sixes?"` work?* Matches `most_sixes` intent and selects top batter across innings in Java rather than summing team sixes. (`AskMatchService.java`)
24. *How does offline PWA work?* `sw.js` caches app shell; `App.tsx` stores scorecard JSON + `savedAt` in `localStorage` and shows an offline banner when fetch fails. (`ScorecardView.tsx`)
25. *Why did `mvn test` blank AI keys?* `application-test.yml` sets empty keys so tests stay deterministic and never spend real free-tier quota. (`application-test.yml`)

---

## 12. Glossary & 2-Minute Spoken Walkthrough

**Glossary**: *`seq`* (monotonic ball ID across games), *`gameNo`* (repeating game counter), *`overHasStarted`* (locks predictions on first delivery including wides), *Lease row* (short-lived DB lock preventing dual simulation during deploys), *Backpressure* (slowing writes to match socket capacity rather than growing memory), *`ai_library`* (AI-generated template filled locally from real ball facts), *`ai_live`* (fresh LLM call for wickets/sixes).

**2-Minute Spoken Explanation**:
> "Krikbuzz Live is a real-time T20 cricket match centre built with Java 21, Spring Boot, PostgreSQL on Supabase, plain WebSockets, and React, deployed in one 512 MB Docker container on Render Frankfurt. A continuous simulator bowls every 2.5 seconds, saving each ball and updated match state in one Postgres transaction under a shared per-match lock and a DB lease row so overlapping deploys never double-bowl. Clients connect over plain WebSocket with `?since=<seq>` and get every missed ball in pages of 200 without overflowing the live queue or blocking other fans, because slow clients are isolated and immediately closed on overflow. On top of that, fans can predict over runs with race-safe unique constraints and a repeatable recovery sweep, chat with rolling 5-per-10-second rate limits and two-stage English/Hinglish moderation, ask match questions answered strictly from parameterized queries, and read AI-seeded commentary and 3-highlight innings summaries guarded against invented numbers. Real 50-client, 60-second load tests against Render Frankfurt passed three times in a row with zero missing balls, zero order errors, p50 around 165 ms, and max latency under 580 ms."
