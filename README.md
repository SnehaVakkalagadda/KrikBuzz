# Krikbuzz Live

A real-time T20 cricket match centre built with **Java 21, Spring Boot 3.5.5, PostgreSQL (Supabase), Flyway, plain WebSocket (`WebSocketHandler`), React + Vite + TypeScript**, and guarded AI features (Gemini primary + Groq fallback) with full offline/no-key fallbacks.

- **Live URL**: https://krikbuzz-live-z5bp.onrender.com
- **Repository**: https://github.com/SnehaVakkalagadda/KrikBuzz
- **Health check**: `GET` / `HEAD` `https://krikbuzz-live-z5bp.onrender.com/api/health`
- **Clock sync**: `GET` `https://krikbuzz-live-z5bp.onrender.com/api/time`

## Features
- **Live Match Simulator (M2)**: Continuous T20 match (`demo`: Deccan Hawks vs Coastal Sharks) bowling every 2.5 seconds with monotonic `seq`, `gameNo`, strike rotation, extras (`wide`, `no-ball`, `bye`, `leg-bye`), bowler quotas (4 overs max, no consecutive overs), all-out, chase end, DB lease row for overlapping Render deploys, and 48-hour retention that never deletes the current game.
- **Gap-Free Realtime WebSocket (M3)**: Plain `WebSocketHandler` at `/ws?matchId=<id>&since=<seq>` (no STOMP, no SockJS), paged DB replay (200 rows/page) with TCP backpressure, lock-free `tryFinishReplay`, immediate close-on-overflow for slow live consumers, fresh per-client `PingMessage` heartbeats, and 2s coalesced presence broadcasts.
- **JWT Auth & Roles (M1)**: BCrypt passwords, `fan` / `admin` enforcement, signup hardcoded to `fan`, admin seeded from env vars.
- **Over Predictions & Leaderboard (M4)**: Predict `0-5`, `6-10`, or `11+` runs for unstarted overs; locked immediately on first delivery (even a wide) via shared per-match lock + Postgres `FOR UPDATE`; duplicate `409`; optional `gameNo` for next game; repeatable recovery sweep reconciles orphaned pending predictions; live leaderboard broadcasts.
- **Moderated Fan Chat (M5)**: Auth → length 1–300 → rolling 5/10s rate limit (`429`) → two-stage English/Hinglish moderation (`422`, single-letter run collapsing + `f**k` masking + optional 2.5s LLM classifier, no-cache on LLM failure) → plain-text XSS-safe rendering.
- **Budgeted AI Commentary, Innings Summary & Ask the Match (M6, G2)**:
  - Startup background seeding of ~10 validated `{batter}`/`{bowler}` templates per situation (16 situations, 4 batched calls, skips already-seeded situations).
  - Live AI commentary upgrade (`ai_live`) for wickets & sixes only when viewers are connected and daily DB budget remains.
  - `CommentaryGuard` rejects invented numbers and other squad players.
  - `Ask the Match` uses word-boundary out-of-scope checks, player-first resolution (full name or unambiguous first name), `most_sixes`/`most_fours` naming the player, unknown player polite refusal, and server-formatted parameterized answers (never executes LLM SQL).
  - `InningsSummaryService` (G2) produces exactly 3 validated highlights when an innings ends, with deterministic template fallback.
- **Mobile-First PWA UI (M7, Bonus 1 & 2)**: Original night-stadium slate + electric emerald design (360px to desktop), accessible tab navigation, polite `aria-live` announcing wickets/over ends only, `prefers-reduced-motion`, free Web Speech API voice button in Ask, and offline scorecard snapshot with `"Last updated"` timestamp.

## Local Setup
1. Copy `.env.example` to `.env` and fill in your Supabase session-pooler credentials (**use `jdbc:postgresql://` format, no `user:pass@`, no brackets**):
   ```properties
   DB_URL=jdbc:postgresql://<host>:5432/postgres?sslmode=require
   DB_USER=postgres.<project-ref>
   DB_PASSWORD=<password>
   DB_SCHEMA=dev
   ```
   Optional: `JWT_SECRET`, `ADMIN_EMAIL`, `ADMIN_PASSWORD`, `GEMINI_API_KEY`, `GROQ_API_KEY`. The app boots and works cleanly without AI keys.
2. **Dev mode** (two terminals):
   ```bash
   mvn spring-boot:run
   # Terminal 2:
   cd frontend && npm install && npm run dev
   ```
   Open http://localhost:5173 (proxies `/api` and `/ws` to `:8080`).
3. **Single URL mode**:
   ```bash
   cd frontend && npm run build && cd ..
   mkdir -p src/main/resources/static && rm -rf src/main/resources/static/*
   cp -r frontend/dist/* src/main/resources/static/
   mvn spring-boot:run
   ```
   Open http://localhost:8080.

## Environment Variables
See [.env.example](.env.example): `DB_URL`, `DB_USER`, `DB_PASSWORD`, `DB_SCHEMA` (`dev` locally, `live` on Render), `JWT_SECRET`, `JWT_EXPIRY_MINUTES`, `ADMIN_EMAIL`, `ADMIN_PASSWORD`, `GEMINI_API_KEY`, `GEMINI_MODEL` (default `gemini-3.5-flash-lite`), `GROQ_API_KEY`, `GROQ_MODEL` (default `openai/gpt-oss-20b`), `AI_BUDGET_CHAT` (150), `AI_BUDGET_ASK` (150), `AI_BUDGET_COMMENTARY` (100), `AI_BUDGET_SUMMARY` (50), `PORT`.

## Key Endpoints
| Method & Path | Auth | Notes |
| --- | --- | --- |
| `GET`/`HEAD /api/health` | Public | `{"status":"ok"}` |
| `GET`/`HEAD /api/time` | Public | `{"epochMs": ...}` |
| `POST /api/auth/signup` | Public | Always creates role `fan`; `409` duplicate |
| `POST /api/auth/login` | Public | Returns `{token, user}` |
| `GET /api/matches`, `GET /api/matches/:id` | Public | Match snapshots |
| `GET /api/matches/:id/scorecard` | Public | Full batting/bowling/FOW + innings 1 archive |
| `GET /api/matches/:id/balls?since=<seq>` | Public | Ascending balls after `seq` |
| `GET /api/matches/:id/commentary-stats` | Public | DB counts for `ai_live`, `ai_library`, `template` |
| `GET /api/matches/:id/summary` | Public | Latest 3-highlight innings summaries |
| `POST /api/matches/:id/simulate` | Admin | Bowls 1 ball immediately |
| `POST /api/matches/:id/predictions` | Login | `{innings, over, bucket, gameNo?}` |
| `GET /api/matches/:id/predictions/me` | Login | User prediction history |
| `GET /api/matches/:id/leaderboard` | Public | Tie-broken ranked leaderboard |
| `GET /api/matches/:id/chat` | Public | Last 50 messages |
| `POST /api/matches/:id/chat` | Login | Rate-limited (`429`) & moderated (`422`) |
| `POST /api/matches/:id/ask` | Login | `{question}` → `{"answer":"..."}` |
| `WS /ws?matchId=<id>&since=<seq>` | Public | Any origin, plain WebSocket |

## Tests & Load Verification
- **Automated suite (embedded PostgreSQL 16.4, never touches Supabase or AI APIs)**:
  ```bash
  mvn test
  ```
  Current verified result: **41/41 tests passed** (unit, contract, concurrency, WebSocket 2,000-ball replay, lease handover, overflow, moderation, Ask, predictions recovery, summary validation, final AI/team/library checks).
- **Live contract & `since=0` check**:
  ```bash
  node scripts/check-live.mjs https://krikbuzz-live-z5bp.onrender.com
  ```
- **50-client, 60-second WebSocket load test** (strictly fails on missing balls, order errors, unexpected duplicates, never-connected clients, `p95 > 1000 ms`, or `max >= 1000 ms`):
  ```bash
  node scripts/load-test.mjs https://krikbuzz-live-z5bp.onrender.com 50 60 demo
  ```
  Measured 3 consecutive strict passes on Render Frankfurt free tier (`p50`: 162–169 ms, `p95`: 307–390 ms, `max`: 426–580 ms, `0` missing). Full logs in [docs/LIVE_TEST_RESULTS.md](docs/LIVE_TEST_RESULTS.md).

## Deployment (Render Free, Frankfurt, Docker)
Single multi-stage [Dockerfile](Dockerfile) (`node:22-alpine` → `maven:3.9-eclipse-temurin-21` → `eclipse-temurin:21-jre-alpine`), non-root, `-XX:MaxRAMPercentage=65.0 -XX:+UseSerialGC -Xss256k`, binds to `${PORT:-8080}`. UptimeRobot pings `/api/health` every 5 minutes.

## Known Limits
- Render free tier has 512 MB RAM and 0.1 vCPU, and may sleep without UptimeRobot pings.
- 48-hour ball retention deletes rows only from finished games (`game_no < current_game_no`).
- Single-instance WebSocket fanout with DB lease + polling for overlapping deploys (optional Redis pub/sub G1 is not implemented).
- Free-tier LLM limits (~450 Gemini/day, ~100 Groq/day); all features degrade cleanly to safe server templates.
