#!/usr/bin/env node
/**
 * Runs contract checks and a full since=0 WebSocket replay check against a live URL.
 * Usage:
 *   node scripts/check-live.mjs <baseUrl>
 */
const baseUrlArg = process.argv[2];
if (!baseUrlArg) {
  console.error("Usage: node scripts/check-live.mjs <baseUrl>");
  process.exit(1);
}
const baseUrl = baseUrlArg.replace(/\/+$/, "");
const wsBase = baseUrl.replace(/^http/i, "ws");

function assert(cond, msg) {
  if (!cond) {
    throw new Error(`ASSERTION FAILED: ${msg}`);
  }
}

async function checkRest() {
  console.log("--- REST Contract Checks ---");

  const healthGet = await fetch(`${baseUrl}/api/health`);
  const healthBody = await healthGet.json();
  assert(healthGet.status === 200 && healthBody.status === "ok", `GET /api/health failed: ${healthGet.status}`);
  console.log("PASS GET /api/health ->", JSON.stringify(healthBody));

  const healthHead = await fetch(`${baseUrl}/api/health`, { method: "HEAD" });
  assert(healthHead.status === 200, `HEAD /api/health failed: ${healthHead.status}`);
  console.log("PASS HEAD /api/health -> 200");

  const timeRes = await fetch(`${baseUrl}/api/time`);
  const timeBody = await timeRes.json();
  assert(timeRes.status === 200 && typeof timeBody.epochMs === "number", `GET /api/time failed: ${timeRes.status}`);
  console.log("PASS GET /api/time ->", JSON.stringify(timeBody));

  const matchesRes = await fetch(`${baseUrl}/api/matches`);
  const matches = await matchesRes.json();
  assert(matchesRes.status === 200 && matches.some((m) => m.id === "demo"), "GET /api/matches missing demo");
  const demo = matches.find((m) => m.id === "demo");
  console.log(`PASS GET /api/matches -> demo seq=${demo.seq} game=${demo.gameNo} score=${demo.score.runs}/${demo.score.wickets} (${demo.score.overs})`);

  const unknownRes = await fetch(`${baseUrl}/api/matches/no-such-match/balls?since=0`);
  const unknownBody = await unknownRes.json();
  assert(unknownRes.status === 404 && unknownBody.error && unknownBody.message, `Expected 404 JSON, got ${unknownRes.status}`);
  console.log("PASS unknown match -> 404", JSON.stringify(unknownBody));

  const simNoAuth = await fetch(`${baseUrl}/api/matches/demo/simulate`, { method: "POST" });
  assert(simNoAuth.status === 401, `simulate without auth expected 401, got ${simNoAuth.status}`);
  console.log("PASS POST /api/matches/demo/simulate (no auth) -> 401");

  const badLogin = await fetch(`${baseUrl}/api/auth/login`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ email: "nonexistent@example.com", password: "wrongpassword" })
  });
  assert(badLogin.status === 401, `bad login expected 401, got ${badLogin.status}`);
  console.log("PASS POST /api/auth/login (bad creds) -> 401");

  const badSignup = await fetch(`${baseUrl}/api/auth/signup`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ email: "not-email", password: "short", name: "" })
  });
  assert(badSignup.status === 400, `bad signup expected 400, got ${badSignup.status}`);
  console.log("PASS POST /api/auth/signup (invalid input) -> 400");

  // Fresh unique fan signup check (always creates role=fan even if role=admin is passed)
  const testEmail = `livecheck-${Date.now()}@example.com`;
  const signupRes = await fetch(`${baseUrl}/api/auth/signup`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ email: testEmail, password: "TestPassword123!", name: "Live Check", role: "admin" })
  });
  const signupBody = await signupRes.json();
  assert(signupRes.status === 201 && signupBody.user?.role === "fan" && signupBody.token, `signup failed: ${signupRes.status}`);
  assert(!("passwordHash" in signupBody.user) && !("password" in signupBody.user), "password leaked");
  console.log(`PASS POST /api/auth/signup -> 201 role=${signupBody.user.role} (no password leaked)`);

  const dupRes = await fetch(`${baseUrl}/api/auth/signup`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ email: testEmail, password: "TestPassword123!", name: "Live Check" })
  });
  assert(dupRes.status === 409, `duplicate signup expected 409, got ${dupRes.status}`);
  console.log("PASS duplicate signup -> 409");

  const simAsFan = await fetch(`${baseUrl}/api/matches/demo/simulate`, {
    method: "POST",
    headers: { Authorization: `Bearer ${signupBody.token}` }
  });
  assert(simAsFan.status === 403, `simulate as fan expected 403, got ${simAsFan.status}`);
  console.log("PASS POST /api/matches/demo/simulate (fan) -> 403");

  return demo.seq;
}

async function checkSinceZeroReplay(snapshotSeq) {
  console.log("\n--- WebSocket since=0 Full Replay Check ---");
  const ballsRes = await fetch(`${baseUrl}/api/matches/demo/balls?since=0`);
  const ballsData = await ballsRes.json();
  assert(ballsRes.status === 200 && Array.isArray(ballsData.balls) && ballsData.balls.length > 0, "GET /balls?since=0 empty");
  const expectedFirst = ballsData.balls[0].seq;
  const expectedCount = ballsData.balls.length;
  const targetSeq = Math.max(snapshotSeq, ballsData.balls[ballsData.balls.length - 1].seq);
  console.log(`DB has ${expectedCount} balls (${expectedFirst}..${targetSeq}); connecting WS with since=0...`);

  const received = [];
  const seen = new Set();
  let duplicates = 0;
  let orderErrors = 0;
  let lastSeq = 0;

  await new Promise((resolve, reject) => {
    const ws = new WebSocket(`${wsBase}/ws?matchId=demo&since=0`);
    const timer = setTimeout(() => {
      try { ws.close(); } catch {}
      reject(new Error(`Timed out after receiving ${received.length} balls (lastSeq=${lastSeq}, targetSeq=${targetSeq})`));
    }, 30_000);

    ws.addEventListener("message", (evt) => {
      const msg = JSON.parse(evt.data);
      if (msg.type !== "ball") return;
      const seq = Number(msg.seq);
      if (seen.has(seq)) duplicates++;
      else seen.add(seq);
      if (seq <= lastSeq) orderErrors++;
      lastSeq = seq;
      received.push(seq);
      if (seq >= targetSeq) {
        clearTimeout(timer);
        ws.close(1000, "done");
        resolve();
      }
    });
    ws.addEventListener("error", (err) => {
      clearTimeout(timer);
      reject(err);
    });
  });

  // Verify no gaps between expectedFirst..targetSeq
  let missing = 0;
  for (let s = expectedFirst; s <= targetSeq; s++) {
    if (!seen.has(s)) missing++;
  }
  console.log(`PASS WS since=0 replay -> received=${received.length} range=${received[0]}..${received[received.length - 1]} missing=${missing} duplicates=${duplicates} orderErrors=${orderErrors}`);
  assert(missing === 0, `since=0 replay missing ${missing} balls`);
  assert(duplicates === 0, `since=0 replay had ${duplicates} duplicates`);
  assert(orderErrors === 0, `since=0 replay had ${orderErrors} order errors`);
}

async function main() {
  const snapshotSeq = await checkRest();
  await checkSinceZeroReplay(snapshotSeq);
  console.log("\nALL LIVE CHECKS PASSED.");
}

main().catch((err) => {
  console.error("\nLIVE CHECK FAILED:", err.message || err);
  process.exit(1);
});
