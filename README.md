# Krikbuzz Live

**Live URL:** https://krikbuzz-live-z5bp.onrender.com

A real-time T20 cricket match centre built with **Java 21, Spring Boot 3.5.5, PostgreSQL (Supabase), Flyway, plain WebSocket (`WebSocketHandler`), React + Vite + TypeScript**, and guarded AI features (Gemini primary + Groq fallback) with full offline/no-key fallbacks.

- **Repository:** https://github.com/SnehaVakkalagadda/KrikBuzz
- **Docs:** [ARCHITECTURE.md](ARCHITECTURE.md) · [PROJECT_CONTEXT.md](PROJECT_CONTEXT.md) · [docs/LIVE_TEST_RESULTS.md](docs/LIVE_TEST_RESULTS.md) · [docs/DECISIONS.md](docs/DECISIONS.md)
- **Health check:** `GET` / `HEAD` `https://krikbuzz-live-z5bp.onrender.com/api/health`
- **Clock sync:** `GET` `https://krikbuzz-live-z5bp.onrender.com/api/time`

## Test Logins (Public Demo Accounts)
These are public demo accounts seeded only if absent from environment variables (`DEMO_FAN_*`, `DEMO_ADMIN_*`):

| Role | Email | Password |
| --- | --- | --- |
| **Fan** | `demo.fan@example.com` | `DemoFan@2026` |
| **Admin** | `demo.admin@example.com` | `DemoAdmin@2026` |

## Feature Status
| Feature | Status | Proof / Notes |
| --- | --- | --- |
| M1 Auth & Roles (BCrypt, JWT, signup=fan, env seeders) | Done | `Phase1ContractTest`, `FinalFixesTest` (demo seeder), live `check-live.mjs` |
| M2 Simulator & Live Feed (T20, monotonic `seq`, `gameNo`, lease, 48h retention) | Done | `CricketSimulatorEngineTest`, `Phase2RealtimeBugsTest` |
| M3 Realtime WebSocket (gap-free paged replay, slow-client isolation, heartbeats) | Done | `Phase2WebSocketTest`, `ClientSessionOverflowTest`, 3x live 50-client strict load tests |
| M4 Predictions & Leaderboard (lock on first wide, unique 409, `gameNo`, recovery sweep) | Done | `Phase3PredictionsTest` (20 concurrent race), `Item5PredictionsTest` |
| M5 Chat & Moderation (5/10s 429, English/Hinglish filter, `f**k`, no-cache on LLM fail) | Done | `Phase4AiChatAskTest`, `Item3ModerationTest` |
| M6 Budgeted AI (daily DB caps, commentary library, `CommentaryGuard`, allowlisted Ask) | Done | `Item2CommentaryTest`, `Item4AskMatchTest`, `FinalFixesTest` |
| M7 Mobile-First Accessible UI (360px–desktop, animations, reduced motion, `aria-live`) | Done | `frontend` Vite build (`77.50 kB` gzipped JS) |
| G1 Optional Redis Pub/Sub multi-instance fanout | **Not done** | DB `simulator_lease` + polling catch-up handles overlapping deploys instead |
| G2 AI Innings Summary (exactly 3 validated highlights + fallback + UI) | Done | `Item6SummaryTest`, `FinalFixesTest` (full game both innings), live `/summary` |
| Bonus 1 Offline PWA Scorecard with "Last updated" time | Done | `manifest.webmanifest`, `sw.js`, `icon.svg`, `localStorage` fallback in `App.tsx` |
| Bonus 2 Voice "Ask the Match" (Web Speech API) | Done | `AskView.tsx` with typed fallback |
| Bonus 3 Web Push for wickets (VAPID) | **Not done** | Not implemented |

## AI Usage Log
| Tool | What it was used for | How it was checked |
| --- | --- | --- |
| **Google Antigravity** | Generated backend, frontend, Flyway migrations, tests, scripts, and documentation from prompts in git commit order (setup/M1/M2 → WS hub/M3 → realtime bug fixes → load test & `/api/time` → M4/M5/M6/M7 → G2/PWA → final guards & docs). | Compiled with `mvn test` (embedded PostgreSQL 16.4), `npm run build`, live `check-live.mjs`, and 50-client `load-test.mjs` against Render. |
| **Claude** | Planning, architecture, prompt drafting, code review, and catching real bugs (replay overflow, broadcast order, chat moderation false positives, wrong AI wicket facts, missing innings 2 summary). | Each reported bug received a regression test before/with its fix and was verified against `mvn test` and the live app. |
| **Me (Sneha)** | Chose the stack, configured Supabase/Render/UptimeRobot/GitHub accounts and environment variables, pushed commits to deploy, and tested the live application. | Verified live deployment health, database schemas, and interactive UI flows. |
| **In-app AI (Gemini primary, Groq backup)** | Commentary library seeding, live wicket/six commentary, optional chat moderation, Ask intent classification, and 3-highlight innings summaries under atomic daily DB budgets. | Guarded by `CommentaryGuard` (digits, number words, dismissal wording, `out for N`, squad names), situation-specific library cleanup, exact-3 summary numeric validation, and deterministic template fallbacks. |

## Local Setup
1. Copy `.env.example` to `.env` and fill in your Supabase session-pooler credentials (**use `jdbc:postgresql://` format, no `user:pass@`, no brackets**):
   ```properties
   DB_URL=jdbc:postgresql://<host>:5432/postgres?sslmode=require
   DB_USER=postgres.<project-ref>
   DB_PASSWORD=<password>
   DB_SCHEMA=dev
   ```
   Optional: `JWT_SECRET`, `ADMIN_EMAIL`, `ADMIN_PASSWORD`, `DEMO_FAN_EMAIL`, `DEMO_FAN_PASSWORD`, `DEMO_ADMIN_EMAIL`, `DEMO_ADMIN_PASSWORD`, `GEMINI_API_KEY`, `GROQ_API_KEY`. The app boots and works cleanly without AI keys.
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
See [.env.example](.env.example): `DB_URL`, `DB_USER`, `DB_PASSWORD`, `DB_SCHEMA` (`dev` locally, `live` on Render), `JWT_SECRET`, `JWT_EXPIRY_MINUTES`, `ADMIN_EMAIL`, `ADMIN_PASSWORD`, `DEMO_FAN_EMAIL`, `DEMO_FAN_PASSWORD`, `DEMO_ADMIN_EMAIL`, `DEMO_ADMIN_PASSWORD`, `GEMINI_API_KEY`, `GEMINI_MODEL` (default `gemini-3.5-flash-lite`), `GROQ_API_KEY`, `GROQ_MODEL` (default `openai/gpt-oss-20b`), `AI_BUDGET_CHAT` (150), `AI_BUDGET_ASK` (150), `AI_BUDGET_COMMENTARY` (100), `AI_BUDGET_SUMMARY` (50), `PORT`.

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
- **Live contract & `since=0` check**:
  ```bash
  node scripts/check-live.mjs https://krikbuzz-live-z5bp.onrender.com
  ```
- **50-client, 60-second WebSocket load test** (fails on missing balls, order errors, unexpected duplicates, never-connected clients, `p95 > 1000 ms`, or `max >= 1000 ms`):
  ```bash
  node scripts/load-test.mjs https://krikbuzz-live-z5bp.onrender.com 50 60 demo
  ```
  Measured results are recorded in [docs/LIVE_TEST_RESULTS.md](docs/LIVE_TEST_RESULTS.md).

## Deployment (Render Free, Frankfurt, Docker)
Single multi-stage [Dockerfile](Dockerfile) (`node:22-alpine` → `maven:3.9-eclipse-temurin-21` → `eclipse-temurin:21-jre-alpine`), non-root, `-XX:MaxRAMPercentage=65.0 -XX:+UseSerialGC -Xss256k`, binds to `${PORT:-8080}`. UptimeRobot pings `/api/health` every 5 minutes.

## Known Limits
- Render free tier has 512 MB RAM and 0.1 vCPU, and may sleep without UptimeRobot pings.
- 48-hour ball retention deletes rows only from finished games (`game_no < current_game_no`).
- Single-instance WebSocket fanout with DB lease + polling for overlapping deploys (optional Redis pub/sub G1 is not implemented).
- Free-tier LLM limits (~450 Gemini/day, ~100 Groq/day); all features degrade cleanly to safe server templates.
