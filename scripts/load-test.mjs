#!/usr/bin/env node
/**
 * Krikbuzz Live WebSocket load & reconnect verifier (Node 22+ native WebSocket).
 * Usage:
 *   node scripts/load-test.mjs <baseUrl> [clients=50] [durationSec=60] [matchId=demo]
 * Example:
 *   node scripts/load-test.mjs https://krikbuzz-live-z5bp.onrender.com 50 60 demo
 */

const baseUrlArg = process.argv[2];
if (!baseUrlArg) {
  console.error("Usage: node scripts/load-test.mjs <baseUrl> [clients=50] [durationSec=60] [matchId=demo]");
  process.exit(1);
}

const baseUrl = baseUrlArg.replace(/\/+$/, "");
const numClients = Number(process.argv[3] || 50);
const durationSec = Number(process.argv[4] || 60);
const matchId = process.argv[5] || "demo";
const wsBase = baseUrl.replace(/^http/i, "ws");
const REWIND_BALLS = 3;

function percentile(sorted, p) {
  if (sorted.length === 0) return 0;
  const idx = Math.min(sorted.length - 1, Math.floor((p / 100) * sorted.length));
  return sorted[idx];
}

async function measureClockOffsetMs(samplesCount = 12) {
  let best = null;
  for (let i = 0; i < samplesCount; i++) {
    const t0 = Date.now();
    const res = await fetch(`${baseUrl}/api/time`);
    const t1 = Date.now();
    if (!res.ok) {
      throw new Error(`GET /api/time failed with ${res.status}`);
    }
    const data = await res.json();
    const rtt = t1 - t0;
    const localMid = (t0 + t1) / 2;
    const offset = Number(data.epochMs) - localMid;
    if (best === null || rtt < best.rtt) {
      best = { rtt, offset };
    }
  }
  return best;
}

async function fetchSnapshotSeq() {
  const res = await fetch(`${baseUrl}/api/matches/${encodeURIComponent(matchId)}`);
  if (!res.ok) {
    throw new Error(`GET /api/matches/${matchId} failed with ${res.status}`);
  }
  const data = await res.json();
  return Number(data.seq || 0);
}

async function main() {
  console.log(`Target: ${baseUrl} | clients=${numClients} | duration=${durationSec}s | matchId=${matchId}`);
  const clock = await measureClockOffsetMs(12);
  console.log(`Clock offset from lowest-RTT sample (12 samples): ${clock.offset.toFixed(1)} ms (RTT ${clock.rtt} ms)`);

  const startSeq = await fetchSnapshotSeq();
  console.log(`Starting snapshot seq: ${startSeq}`);

  const stats = [];
  const allDelays = [];
  const slowEvents = [];
  const activeSockets = new Set();
  let stopped = false;

  function connectClient(idx, sinceSeq) {
    const c = stats[idx];
    const url = `${wsBase}/ws?matchId=${encodeURIComponent(matchId)}&since=${sinceSeq}`;
    const ws = new WebSocket(url);
    activeSockets.add(ws);

    ws.addEventListener("open", () => {
      c.connects++;
    });

    ws.addEventListener("message", (event) => {
      let msg;
      try {
        msg = JSON.parse(event.data);
      } catch {
        return;
      }
      if (msg.type !== "ball") return;

      const seq = Number(msg.seq);
      const recvServerAligned = Date.now() + clock.offset;
      const sentMs = msg.ts ? Date.parse(msg.ts) : recvServerAligned;
      // Do NOT clamp negative delays to 0 — report them honestly.
      const delayMs = recvServerAligned - sentMs;

      if (c.seen.has(seq)) {
        c.duplicates++;
      } else {
        c.seen.add(seq);
        if (seq <= c.lastSeq) {
          c.orderErrors++;
        }
        c.lastSeq = Math.max(c.lastSeq, seq);
        if (seq > startSeq && c.isLivePhase) {
          allDelays.push(delayMs);
          if (delayMs >= 800) {
            slowEvents.push({ client: idx, seq, delayMs: Math.round(delayMs), reconnectGroup: c.inReconnectGroup, ts: msg.ts });
          }
        }
      }
    });

    ws.addEventListener("error", () => {
      c.errors++;
    });

    ws.addEventListener("close", (evt) => {
      activeSockets.delete(ws);
      c.closes.push(`${evt.code}:${evt.reason || ""}`);
      if (!stopped && c.shouldReconnect) {
        c.shouldReconnect = false;
        const rewind = Math.max(startSeq, c.lastSeq - REWIND_BALLS);
        setTimeout(() => {
          if (!stopped) {
            c.isLivePhase = false;
            const next = connectClient(idx, rewind);
            setTimeout(() => { c.isLivePhase = true; }, 1000);
            c.ws = next;
          }
        }, 400 + Math.floor(Math.random() * 600));
      }
    });

    return ws;
  }

  for (let i = 0; i < numClients; i++) {
    stats.push({
      id: i,
      seen: new Set(),
      lastSeq: startSeq,
      duplicates: 0,
      orderErrors: 0,
      errors: 0,
      connects: 0,
      closes: [],
      inReconnectGroup: false,
      shouldReconnect: false,
      isLivePhase: true,
      ws: null
    });
    stats[i].ws = connectClient(i, startSeq);
  }

  const reconnectCount = Math.max(1, Math.floor(numClients * 0.2));
  const reconnectTimer = setTimeout(() => {
    console.log(`Forcing ${reconnectCount} clients to reconnect (rewind ${REWIND_BALLS} balls)...`);
    for (let i = 0; i < reconnectCount; i++) {
      const c = stats[i];
      if (c.ws && c.ws.readyState === WebSocket.OPEN) {
        c.inReconnectGroup = true;
        c.shouldReconnect = true;
        c.ws.close(1000, "planned_reconnect_test");
      }
    }
  }, Math.floor((durationSec * 1000) / 2));

  await new Promise((resolve) => setTimeout(resolve, durationSec * 1000));
  stopped = true;
  clearTimeout(reconnectTimer);

  // Brief grace period for in-flight last ball delivery
  await new Promise((resolve) => setTimeout(resolve, 600));
  const endSeq = await fetchSnapshotSeq();

  for (const ws of activeSockets) {
    try { ws.close(1000, "done"); } catch {}
  }

  let totalMissing = 0;
  let expectedReconnectDuplicates = 0;
  let unexpectedDuplicates = 0;
  let totalOrderErrors = 0;
  let totalErrors = 0;
  let neverConnected = 0;
  let totalBallsReceived = 0;
  const missingDetails = [];

  for (const c of stats) {
    if (c.connects === 0) {
      neverConnected++;
    }
    if (c.inReconnectGroup) {
      const allowed = Math.min(c.duplicates, REWIND_BALLS);
      expectedReconnectDuplicates += allowed;
      unexpectedDuplicates += Math.max(0, c.duplicates - REWIND_BALLS);
    } else {
      unexpectedDuplicates += c.duplicates;
    }
    totalOrderErrors += c.orderErrors;
    totalErrors += c.errors;
    totalBallsReceived += c.seen.size;

    if (endSeq > startSeq) {
      const clientMissing = [];
      for (let seq = startSeq + 1; seq < endSeq; seq++) {
        if (!c.seen.has(seq)) {
          totalMissing++;
          clientMissing.push(seq);
        }
      }
      if (clientMissing.length > 0 && missingDetails.length < 12) {
        missingDetails.push({
          client: c.id,
          reconnectGroup: c.inReconnectGroup,
          connects: c.connects,
          closes: c.closes,
          received: c.seen.size,
          missingCount: clientMissing.length,
          firstMissing: clientMissing[0],
          lastMissing: clientMissing[clientMissing.length - 1]
        });
      }
    }
  }

  allDelays.sort((a, b) => a - b);
  const p50 = percentile(allDelays, 50);
  const p95 = percentile(allDelays, 95);
  const minDelay = allDelays.length ? allDelays[0] : 0;
  const maxDelay = allDelays.length ? allDelays[allDelays.length - 1] : 0;
  const negativeSamples = allDelays.filter((d) => d < 0).length;

  const failures = [];
  if (totalMissing > 0) failures.push(`missingBalls=${totalMissing}`);
  if (totalOrderErrors > 0) failures.push(`orderErrors=${totalOrderErrors}`);
  if (unexpectedDuplicates > 0) failures.push(`unexpectedDuplicates=${unexpectedDuplicates}`);
  if (neverConnected > 0) failures.push(`neverConnected=${neverConnected}`);
  if (allDelays.length > 0 && p95 > 1000) failures.push(`p95DelayMs=${Math.round(p95)} > 1000`);
  if (allDelays.length > 0 && maxDelay >= 1000) failures.push(`maxDelayMs=${Math.round(maxDelay)} >= 1000`);

  slowEvents.sort((a, b) => b.delayMs - a.delayMs);

  const report = {
    baseUrl,
    clients: numClients,
    durationSec,
    clockOffsetMs: Number(clock.offset.toFixed(1)),
    clockMinRttMs: clock.rtt,
    seqRange: `${startSeq} -> ${endSeq} (${Math.max(0, endSeq - startSeq)} new balls)`,
    neverConnected,
    totalBallsReceived,
    missingBalls: totalMissing,
    expectedReconnectDuplicates,
    unexpectedDuplicates,
    orderErrors: totalOrderErrors,
    socketErrors: totalErrors,
    latencyMs: {
      samples: allDelays.length,
      negativeSamples,
      min: Math.round(minDelay),
      p50: Math.round(p50),
      p95: Math.round(p95),
      max: Math.round(maxDelay)
    },
    passed: failures.length === 0,
    failures,
    slowestOver800ms: slowEvents.slice(0, 10),
    missingSample: missingDetails
  };

  console.log("\n=== LOAD TEST REPORT ===");
  console.log(JSON.stringify(report, null, 2));

  if (failures.length > 0) {
    process.exitCode = 1;
  }
}

main().catch((err) => {
  console.error("Load test failed:", err);
  process.exit(1);
});
