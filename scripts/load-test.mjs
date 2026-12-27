#!/usr/bin/env node
/**
 * Krikbuzz Live WebSocket load & reconnect verifier (Node 22+ native WebSocket).
 * Usage:
 *   node scripts/load-test.mjs <baseUrl> [clients=50] [durationSec=60] [matchId=demo]
 * Example:
 *   node scripts/load-test.mjs http://localhost:8080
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

function percentile(sorted, p) {
  if (sorted.length === 0) return 0;
  const idx = Math.min(sorted.length - 1, Math.floor((p / 100) * sorted.length));
  return sorted[idx];
}

async function measureClockOffsetMs() {
  const samples = [];
  for (let i = 0; i < 3; i++) {
    const t0 = Date.now();
    const res = await fetch(`${baseUrl}/api/health`);
    const t1 = Date.now();
    const dateHdr = res.headers.get("date");
    if (dateHdr) {
      const serverMs = new Date(dateHdr).getTime() + 500; // Date header has 1s precision; +500ms midpoint
      const localMid = (t0 + t1) / 2;
      samples.push(serverMs - localMid);
    }
  }
  if (samples.length === 0) return 0;
  samples.sort((a, b) => a - b);
  return samples[Math.floor(samples.length / 2)];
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
  const clockOffsetMs = await measureClockOffsetMs();
  console.log(`Estimated server-local clock offset: ${Math.round(clockOffsetMs)} ms`);

  const startSeq = await fetchSnapshotSeq();
  console.log(`Starting snapshot seq: ${startSeq}`);

  const stats = [];
  const allDelays = [];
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
      const recvServerAligned = Date.now() + clockOffsetMs;
      const sentMs = msg.ts ? Date.parse(msg.ts) : recvServerAligned;
      const delayMs = Math.max(0, recvServerAligned - sentMs);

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
        }
      }
      if (c.firstSeq === null || seq < c.firstSeq) c.firstSeq = seq;
      if (c.maxSeq === null || seq > c.maxSeq) c.maxSeq = seq;
    });

    ws.addEventListener("error", () => {
      c.errors++;
    });

    ws.addEventListener("close", () => {
      activeSockets.delete(ws);
      if (!stopped && c.shouldReconnect) {
        c.shouldReconnect = false;
        const rewind = Math.max(startSeq, c.lastSeq - 3);
        setTimeout(() => {
          if (!stopped) {
            c.isLivePhase = false;
            const next = connectClient(idx, rewind);
            // Allow replay burst to finish before tracking live latency again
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
      firstSeq: null,
      maxSeq: null,
      lastSeq: startSeq,
      duplicates: 0,
      orderErrors: 0,
      errors: 0,
      connects: 0,
      shouldReconnect: false,
      isLivePhase: true,
      ws: null
    });
    stats[i].ws = connectClient(i, startSeq);
  }

  // Force ~20% of clients to disconnect & replay from an older seq halfway through.
  const reconnectTimer = setTimeout(() => {
    const count = Math.max(1, Math.floor(numClients * 0.2));
    console.log(`Forcing ${count} clients to reconnect and replay...`);
    for (let i = 0; i < count; i++) {
      const c = stats[i];
      if (c.ws && c.ws.readyState === WebSocket.OPEN) {
        c.shouldReconnect = true;
        c.ws.close(1000, "planned_reconnect_test");
      }
    }
  }, Math.floor((durationSec * 1000) / 2));

  await new Promise((resolve) => setTimeout(resolve, durationSec * 1000));
  stopped = true;
  clearTimeout(reconnectTimer);

  for (const ws of activeSockets) {
    try { ws.close(1000, "done"); } catch {}
  }

  const endSeq = await fetchSnapshotSeq();
  let totalMissing = 0;
  let totalDuplicates = 0;
  let totalOrderErrors = 0;
  let totalErrors = 0;
  let totalBallsReceived = 0;

  for (const c of stats) {
    totalDuplicates += c.duplicates;
    totalOrderErrors += c.orderErrors;
    totalErrors += c.errors;
    totalBallsReceived += c.seen.size;
    if (endSeq > startSeq) {
      for (let seq = startSeq + 1; seq <= endSeq; seq++) {
        if (!c.seen.has(seq)) {
          // Allow the very last in-flight ball at shutdown to be absent
          if (seq < endSeq) totalMissing++;
        }
      }
    }
  }

  allDelays.sort((a, b) => a - b);
  const report = {
    baseUrl,
    clients: numClients,
    durationSec,
    seqRange: `${startSeq} -> ${endSeq} (${Math.max(0, endSeq - startSeq)} new balls)`,
    totalBallsReceived,
    missingBalls: totalMissing,
    duplicates: totalDuplicates,
    orderErrors: totalOrderErrors,
    socketErrors: totalErrors,
    latencyMs: {
      samples: allDelays.length,
      p50: Math.round(percentile(allDelays, 50)),
      p95: Math.round(percentile(allDelays, 95)),
      max: allDelays.length ? Math.round(allDelays[allDelays.length - 1]) : 0
    }
  };

  console.log("\n=== LOAD TEST REPORT ===");
  console.log(JSON.stringify(report, null, 2));

  if (totalOrderErrors > 0) {
    process.exitCode = 1;
  }
}

main().catch((err) => {
  console.error("Load test failed:", err);
  process.exit(1);
});
