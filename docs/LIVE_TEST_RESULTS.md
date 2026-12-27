# Live Test Results (Render Frankfurt Free Tier)

Target URL: `https://krikbuzz-live-z5bp.onrender.com`
Date: `2026-12-27`
Deployed commit tested: `0f39708`

## 1. REST Contract & `since=0` Replay (`node scripts/check-live.mjs`)
- `GET /api/health` -> `200 {"status":"ok"}`
- `HEAD /api/health` -> `200`
- `GET /api/time` -> `200 {"epochMs":1798367038063}`
- `GET /api/matches` -> `200 demo seq=751 game=4 score=53/3 (6.3)`
- Unknown match `GET /api/matches/no-such-match/balls?since=0` -> `404 {"message":"Unknown match: no-such-match","error":"match_not_found"}`
- `POST /api/matches/demo/simulate` (no auth) -> `401`
- `POST /api/auth/login` (bad creds) -> `401`
- `POST /api/auth/signup` (invalid input) -> `400`
- `POST /api/auth/signup` (with `role:"admin"`) -> `201 role=fan` (no password leaked)
- Duplicate signup -> `409`
- `POST /api/matches/demo/simulate` (fan) -> `403`
- `WS /ws?matchId=demo&since=0` -> `DB has 754 balls (1..754); received=754 range=1..754 missing=0 duplicates=0 orderErrors=0`

Result: **ALL LIVE CHECKS PASSED.**

## 2. 50-Client, 60-Second Load Test (`node scripts/load-test.mjs`)

### Run 1 (commit `0f39708`)
- `clockOffsetMs`: `5`, `clockMinRttMs`: `168`
- `seqRange`: `758 -> 782 (24 new balls)`
- `neverConnected`: `0`
- `totalBallsReceived`: `883`
- `missingBalls`: `300` (**FAIL**)
- `expectedReconnectDuplicates`: `27`
- `unexpectedDuplicates`: `0`
- `orderErrors`: `0`
- `socketErrors`: `0`
- `latencyMs`: `samples=882, negativeSamples=0, min=146, p50=164, p95=363, max=2472`

### Run 2 (with per-client close diagnostics on commit `0f39708`)
- `clockOffsetMs`: `7.5`, `clockMinRttMs`: `155`
- `seqRange`: `812 -> 837 (25 new balls)`
- `neverConnected`: `0`
- `totalBallsReceived`: `1154`
- `missingBalls`: `90` (**FAIL** — 6 clients closed abnormally with `1006:` at seq 817 & 825; all 10 reconnect-group clients passed!)
- `expectedReconnectDuplicates`: `30` (exact 3×10!)
- `unexpectedDuplicates`: `0`
- `orderErrors`: `0`
- `socketErrors`: `0`
- `latencyMs`: `samples=1150, negativeSamples=0, min=156, p50=163, p95=1072, max=3844`

### Root Causes Found & Fixed (Deployed in `1fae9d1`)
1. **Shared mutable `PingMessage(ByteBuffer)`** in `MatchWebSocketHub.sendHeartbeats()` was reused across 4 sender threads, corrupting buffer position/limit and causing `IllegalStateException` / abnormal closes (`1006`). Fixed by allocating a fresh `new PingMessage(ByteBuffer.wrap(new byte[]{1}))` per client.
2. **Unthrottled `broadcastPresence()`** sent `N^2` JSON frames (~2,500 frames when 50 clients connected simultaneously) on Render's 0.1 vCPU, spiking p95 latency. Fixed by coalescing presence updates to at most once every 2 seconds per match.

## 3. Post-Fix 50-Client, 60-Second Load Tests (Deployed commit `1fae9d1`, strict `max < 1000 ms`)

### Post-Fix Run 1 (seq `1103 -> 1127`, 24 new balls)
- `clockOffsetMs`: `3`, `clockMinRttMs`: `170`
- `neverConnected`: `0`, `totalBallsReceived`: `1200`, `missingBalls`: `0`
- `expectedReconnectDuplicates`: `30`, `unexpectedDuplicates`: `0`, `orderErrors`: `0`, `socketErrors`: `0`
- `latencyMs`: `samples=1200, negativeSamples=0, min=156, p50=169, p95=385, max=1423`
- Note: 0 missing/errors; 1 spike > 1000 ms (`max=1423`). Tightened `scripts/load-test.mjs` to fail on `max >= 1000` and log events >= 800 ms.

### Post-Fix Run 2 — STRICT PASS 1/3 (seq `1138 -> 1162`, 24 new balls)
- `clockOffsetMs`: `3`, `clockMinRttMs`: `164`
- `neverConnected`: `0`, `totalBallsReceived`: `1200`, `missingBalls`: `0`
- `expectedReconnectDuplicates`: `30`, `unexpectedDuplicates`: `0`, `orderErrors`: `0`, `socketErrors`: `0`
- `latencyMs`: `samples=1200, negativeSamples=0, min=148, p50=162, p95=307, max=426`
- `slowestOver800ms`: `[]`, `passed`: `true`

### Post-Fix Run 3 — STRICT PASS 2/3 (seq `1169 -> 1193`, 24 new balls)
- `clockOffsetMs`: `8`, `clockMinRttMs`: `160`
- `neverConnected`: `0`, `totalBallsReceived`: `1200`, `missingBalls`: `0`
- `expectedReconnectDuplicates`: `30`, `unexpectedDuplicates`: `0`, `orderErrors`: `0`, `socketErrors`: `0`
- `latencyMs`: `samples=1200, negativeSamples=0, min=160, p50=169, p95=390, max=479`
- `slowestOver800ms`: `[]`, `passed`: `true`

### Post-Fix Run 4 — STRICT PASS 3/3 (seq `1202 -> 1226`, 24 new balls)
- `clockOffsetMs`: `4`, `clockMinRttMs`: `170`
- `neverConnected`: `0`, `totalBallsReceived`: `1200`, `missingBalls`: `0`
- `expectedReconnectDuplicates`: `30`, `unexpectedDuplicates`: `0`, `orderErrors`: `0`, `socketErrors`: `0`
- `latencyMs`: `samples=1198, negativeSamples=0, min=146, p50=167, p95=348, max=580`
- `slowestOver800ms`: `[]`, `passed`: `true`

**Result: 3/3 consecutive strict passes (3,600/3,600 balls delivered, 0 missing, 0 order errors, 0 unexpected duplicates, max 426–580 ms).**
