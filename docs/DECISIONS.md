# Design Decisions (Krikbuzz Live)

## 2026-12-27 — Phase 1 Decisions
1. **Spring Boot 3.5.5 + Spring JDBC (`JdbcTemplate`)**: Chosen over JPA/Hibernate to keep per-ball DB round trips explicit and minimal (Hikari pool max 5), avoid lazy-loading bugs, and stay well within the 512 MB RAM budget on Render free tier.
2. **Java 21 target**: Compiled with `<java.version>21</java.version>` so the Docker image (`eclipse-temurin:21-jre-alpine`) and Render match cleanly.
3. **Database schema isolation (`DB_SCHEMA`)**: Default `dev` locally, `live` on Render, `test` in embedded PostgreSQL tests. Applied via both Flyway (`schemas`, `default-schema`) and pgJDBC `currentSchema` parameter so Supabase session pooler (port 5432) always resolves the right schema.
4. **LLM model defaults verified**:
   - Gemini default: `gemini-3.5-flash-lite` (active production model in the Gemini 3 lite tier).
   - Groq default: `openai/gpt-oss-20b` (Llama models are no longer on Groq's free tier; `openai/gpt-oss-20b` is available without a card).
   - Both are configurable via `GEMINI_MODEL` and `GROQ_MODEL`.
5. **Simulator teams & bowler rule**: Two fictional teams (**Deccan Hawks** vs **Coastal Sharks**), 11 invented players each, with 6 designated bowlers per side so the 4-over limit and no-consecutive-overs rule always have an eligible bowler.
6. **Ball `over` and `ballInOver` numbering**: `over` is 1-based (`1..20`) to match prediction API numbering. `ballInOver` is the legal ball count within that over (`1..6` for legal balls; unchanged on wides/no-balls, so a wide before the first legal ball reports `0`).
7. **Monotonic `seq` and `gameNo`**: `seq` strictly increases forever and never resets across innings or games. `game_no` separates repeated games on the `"demo"` match so predictions and queries never clash.
8. **Simulator locking and lease**: Each ball uses an in-process per-match `ReentrantLock` AND a Postgres `SELECT ... FOR UPDATE` row lock inside the transaction, so the 2.5s timer and `POST /api/matches/:id/simulate` never duplicate or skip `seq`. A `simulator_lease` table ensures only one instance bowls during overlapping Render deployments; non-lease instances poll the DB and broadcast new balls to their clients.
9. **48-hour ball retention**: A scheduled cleanup removes balls older than 48 hours *only* from finished games (`game_no < current_game_no`), so the current game is never deleted.
10. **JWT secret fallback**: In local dev/tests when `JWT_SECRET` is missing, generate a random ephemeral 256-bit key per startup and log a warning (never log the key). Production should always set `JWT_SECRET` (min 32 bytes) via env.
11. **Embedded PostgreSQL for tests**: Uses `io.zonky.test:embedded-postgres` with darwin-arm64v8 and linux-amd64 binaries so automated tests run against real PostgreSQL and never touch Supabase.
12. **Admin seeding**: Seeded only when both `ADMIN_EMAIL` and `ADMIN_PASSWORD` are non-blank, using `ON CONFLICT (email) DO NOTHING` (never overwrites existing users or logs credentials).

## 2026-12-27 — Phase 2 Decisions
1. **Plain WebSocketHandler (no STOMP/SockJS)**: Registered at `/ws` with `setAllowedOrigins("*")` so external testers and browsers connect cleanly.
2. **Slow-client isolation**: Each `ClientSession` uses a bounded queue (`MAX_CLIENT_QUEUE = 128`) drained asynchronously on a shared 4-thread pool (`ws-sender`). Only one thread writes to a given session at a time, and overflowing clients are closed (`POLICY_VIOLATION`) so they can reconnect and replay without stalling other viewers.
3. **SpaForwardController excludes `/api` and `/ws`**: Spring's `RequestMappingHandlerMapping` has higher priority than `WebSocketHandlerMapping`, so the SPA catch-all uses `/{path:(?!api$|ws$)[^\\.]*}` so `/ws` handshakes always reach `MatchWebSocketHandler`.
4. **Native WebSocket load test**: `scripts/load-test.mjs` uses Node 22's built-in `WebSocket` (zero extra npm deps) and corrects clock skew using the server's HTTP `Date` header on `/api/health`.
5. **512 MB RAM Docker tuning**: Multi-stage Dockerfile (`node:22-alpine` -> `maven:3.9-eclipse-temurin-21` -> `eclipse-temurin:21-jre-alpine`) runs as non-root with `-XX:MaxRAMPercentage=65.0 -XX:+UseSerialGC -Xss256k`, binding to `${PORT:-8080}`.

## 2026-12-27 — Phase 2 Realtime Bug Fixes
1. **Paged replay without `MAX_CLIENT_QUEUE` overflow**: `MatchWebSocketHub` replays in pages of 200 on a 2-thread `replayPool` directly over `sendLock` with real TCP backpressure. Live balls arriving during a long replay buffer up to `maxQueue`; if more arrive, `dirtyDuringReplay` clears the buffer and re-pages from PostgreSQL instead of dropping or closing.
2. **Immediate close-on-overflow**: When a live client overflows `MAX_CLIENT_QUEUE`, `ClientSession` sets `closed = true` inside `replayLock`, clears pending queues, and closes the socket asynchronously so no later ball is ever sent after a gap. Strict lock order: `replayLock -> sendLock`.
3. **Ordered post-commit broadcasts**: `MatchService` enqueues committed `SimulationStep`s into a per-match FIFO queue while holding `matchLock`, releases `matchLock`, and drains under a separate `broadcastLock` so `seq N+1` never overtakes `seq N` and DB writes never wait on sockets. In `ClientSession`, the `seq` check and enqueue share `replayLock`.
4. **Lease handover catch-up**: `MatchSimulatorScheduler` tracks `hadLease` and calls `pollAndBroadcastNewBalls()` before bowling when acquiring the lease; `MatchService.drainPendingBroadcasts()` also catches up any DB gap `(lastBroadcastSeq, seq)` before dispatching the newly bowled ball.

## 2026-12-27 — Live Load Test Fixes & Phases 3–5 Decisions
1. **Fresh `PingMessage` per client**: Sharing a single `PingMessage(ByteBuffer)` across sender threads corrupted buffer position/limit during concurrent sends on Render; fixed to allocate per client.
2. **Debounced presence broadcasts**: Coalesced join/leave presence updates to a 2-second scheduled flush so 50 simultaneous connects produce ~50 frames instead of ~2,500 on Render's 0.1 vCPU.
3. **Global 404/405 JSON error handling**: Handled `NoResourceFoundException`, `NoHandlerFoundException`, and `HttpRequestMethodNotSupportedException` cleanly in `GlobalExceptionHandler` and allowed all methods through security on `/api/health` and `/api/time` so unsupported methods return `405` JSON.
4. **Tests never spend AI quota**: Explicitly blanked `gemini-api-key` and `groq-api-key` in `src/test/resources/application-test.yml` so `mvn test` stays offline and deterministic even when `.env` has live AI keys.
5. **UI design (Phase 5)**: Original night-stadium slate + electric emerald design (responsive 360px to desktop), zero `dangerouslySetInnerHTML`, `prefers-reduced-motion` respected, polite `aria-live` region announcing wickets and over ends only, and free browser Web Speech API voice button in Ask with typed fallback.



