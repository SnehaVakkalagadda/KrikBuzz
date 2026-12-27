import { useCallback, useEffect, useState } from "react";
import { useMatchSocket } from "./useMatchSocket";
import type { BallMessage, MatchSummary } from "./types";

function pillClass(label: string): string {
  if (label === "W") return "pill wicket";
  if (label === "6" || label.startsWith("6")) return "pill six";
  if (label === "4" || label.startsWith("4")) return "pill four";
  return "pill";
}

function ballLabel(ball: BallMessage): string {
  if (ball.wicket) return "W";
  if (ball.extraType === "wide") return ball.extras === 1 ? "wd" : `${ball.extras}wd`;
  if (ball.extraType === "no-ball") return ball.runs ? `${ball.runs}nb` : "nb";
  if (ball.extraType === "bye") return `${ball.extras}b`;
  if (ball.extraType === "leg-bye") return `${ball.extras}lb`;
  return String(ball.runs);
}

export function App() {
  const [match, setMatch] = useState<MatchSummary | null>(null);
  const [balls, setBalls] = useState<BallMessage[]>([]);
  const [initialSeq, setInitialSeq] = useState<number | null>(null);
  const [viewers, setViewers] = useState<number>(1);
  const [error, setError] = useState<string | null>(null);
  const [announcement, setAnnouncement] = useState<string>("");

  useEffect(() => {
    let active = true;
    async function load() {
      try {
        const res = await fetch("/api/matches/demo");
        if (!res.ok) throw new Error(`HTTP ${res.status}`);
        const snap: MatchSummary = await res.json();
        if (!active) return;
        setMatch(snap);
        const recentSince = Math.max(0, snap.seq - 18);
        const bRes = await fetch(`/api/matches/demo/balls?since=${recentSince}`);
        if (bRes.ok) {
          const data: { balls: BallMessage[] } = await bRes.json();
          if (active) setBalls([...data.balls].reverse());
        }
        setInitialSeq(snap.seq);
      } catch (err) {
        if (active) setError(err instanceof Error ? err.message : "Failed to load match");
      }
    }
    load();
    return () => { active = false; };
  }, []);

  const handleBall = useCallback((ball: BallMessage) => {
    setBalls((prev) => {
      if (prev.some((b) => b.seq === ball.seq)) return prev;
      return [ball, ...prev].slice(0, 60);
    });
    setMatch((prev) => {
      if (!prev) return prev;
      const sameOver = prev.gameNo === ball.gameNo && prev.innings === ball.innings &&
        Math.floor((ball.ballInOver === 0 ? 1 : ball.ballInOver) / 7) === 0;
      const newOverStarted = prev.gameNo !== ball.gameNo || prev.innings !== ball.innings;
      const nextStrip = newOverStarted
        ? [ballLabel(ball)]
        : [...(prev.currentOverBalls || []), ballLabel(ball)];
      const isLegal = ball.extraType !== "wide" && ball.extraType !== "no-ball";
      const trimmed = ball.ballInOver === 6 && isLegal ? [] : (sameOver ? nextStrip.slice(-8) : nextStrip);
      return {
        ...prev,
        gameNo: ball.gameNo,
        innings: ball.innings,
        seq: ball.seq,
        score: ball.score,
        currentOverBalls: trimmed,
        updatedAt: ball.ts
      };
    });
    if (ball.wicket) {
      setAnnouncement(`Wicket! ${ball.batter} is out. Score ${ball.score.runs} for ${ball.score.wickets}.`);
    } else if (ball.ballInOver === 6 && !ball.extraType) {
      setAnnouncement(`End of over ${ball.over}. Score ${ball.score.runs} for ${ball.score.wickets}.`);
    }
  }, []);

  const connection = useMatchSocket({
    matchId: "demo",
    initialSeq,
    onBall: handleBall,
    onPresence: setViewers
  });

  return (
    <>
      <header className="topbar">
        <div className="brand">
          <span className="brand-dot" aria-hidden="true" />
          <span>Krikbuzz Live</span>
        </div>
        <div className="badges">
          <span className={`badge ${connection}`} role="status">
            {connection === "live" ? "Live" : connection === "reconnecting" ? "Reconnecting" : "Offline"}
          </span>
          <span className="badge">{viewers} watching</span>
        </div>
      </header>

      <main className="shell">
        <div className="sr-only" aria-live="polite">{announcement}</div>
        {error && <p role="alert">Could not load match: {error}</p>}
        {!match && !error && <p>Loading live match…</p>}

        {match && (
          <>
            <section className="scoreboard" aria-label="Live scoreboard">
              <div className="score-row">
                <div>
                  <div className="team-label">
                    {match.title} · Game #{match.gameNo} · Innings {match.innings}
                  </div>
                  <div className="big-score">
                    {match.battingTeam}: {match.score.runs}/{match.score.wickets}
                    <span className="overs">({match.score.overs})</span>
                  </div>
                </div>
                <div className="team-label">
                  CRR {match.score.runRate.toFixed(2)}
                  {match.score.target !== null ? ` · Target ${match.score.target}` : ""}
                </div>
              </div>

              <div className="over-strip" aria-label="Current over">
                <span className="team-label">This over:</span>
                {(match.currentOverBalls || []).length === 0 ? (
                  <span className="team-label">Waiting for next ball…</span>
                ) : (
                  match.currentOverBalls.map((lbl, i) => (
                    <span key={i} className={pillClass(lbl)}>{lbl}</span>
                  ))
                )}
              </div>

              <div className="meta-grid">
                <span>Seq #{match.seq}</span>
                {match.lastResult && <span>Prev: {match.lastResult}</span>}
              </div>
            </section>

            <section className="feed" aria-label="Ball by ball commentary">
              {balls.length === 0 ? (
                <p>No balls bowled yet. First delivery arrives every 2.5 seconds.</p>
              ) : (
                balls.map((ball) => {
                  const tone = ball.wicket ? "wicket" : ball.runs === 6 ? "six" : ball.runs === 4 ? "four" : "";
                  return (
                    <article key={ball.seq} className={`ball-card ${tone}`}>
                      <div>
                        <div className="ball-over">{ball.over - 1}.{ball.ballInOver}</div>
                        <span className={pillClass(ballLabel(ball))}>{ballLabel(ball)}</span>
                      </div>
                      <div>
                        <div className="ball-commentary">{ball.commentary}</div>
                        <div className="ball-sub">
                          {ball.bowler} to {ball.batter} · {ball.score.runs}/{ball.score.wickets} ({ball.score.overs})
                        </div>
                      </div>
                    </article>
                  );
                })
              )}
            </section>
          </>
        )}
      </main>
    </>
  );
}
