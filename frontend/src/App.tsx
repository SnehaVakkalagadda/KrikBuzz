import { useCallback, useEffect, useState } from "react";
import { apiFetch } from "./api";
import { AskView } from "./components/AskView";
import { AuthModal } from "./components/AuthModal";
import { ChatView } from "./components/ChatView";
import { LeaderboardView } from "./components/LeaderboardView";
import { PredictView } from "./components/PredictView";
import { ScorecardView } from "./components/ScorecardView";
import { useMatchSocket } from "./useMatchSocket";
import type {
  AuthUser,
  BallMessage,
  ChatMessageView,
  InningsSummaryView,
  LeaderboardEntry,
  MatchSummary,
  ScorecardResponse
} from "./types";

type Tab = "live" | "matches" | "scorecard" | "predict" | "leaderboard" | "chat" | "ask" | "admin";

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

function loadStoredAuth(): { token: string | null; user: AuthUser | null } {
  try {
    const token = localStorage.getItem("krikbuzz:token");
    const rawUser = localStorage.getItem("krikbuzz:user");
    if (token && rawUser) {
      return { token, user: JSON.parse(rawUser) as AuthUser };
    }
  } catch {
    // ignore corrupted storage
  }
  return { token: null, user: null };
}

export function App() {
  const initialAuth = loadStoredAuth();
  const [token, setToken] = useState<string | null>(initialAuth.token);
  const [user, setUser] = useState<AuthUser | null>(initialAuth.user);
  const [showAuth, setShowAuth] = useState(false);

  const [tab, setTab] = useState<Tab>("live");
  const [matches, setMatches] = useState<MatchSummary[]>([]);
  const [matchId, setMatchId] = useState<string>("demo");
  const [match, setMatch] = useState<MatchSummary | null>(null);
  const [scorecard, setScorecard] = useState<ScorecardResponse | null>(null);
  const [offlineUpdatedAt, setOfflineUpdatedAt] = useState<string | null>(null);
  const [summaries, setSummaries] = useState<InningsSummaryView[]>([]);
  const [balls, setBalls] = useState<BallMessage[]>([]);
  const [leaderboard, setLeaderboard] = useState<LeaderboardEntry[]>([]);
  const [leaderboardLoading, setLeaderboardLoading] = useState(false);
  const [chat, setChat] = useState<ChatMessageView[]>([]);
  const [initialSeq, setInitialSeq] = useState<number | null>(null);
  const [viewers, setViewers] = useState<number>(1);
  const [error, setError] = useState<string | null>(null);
  const [announcement, setAnnouncement] = useState<string>("");
  const [burstBanner, setBurstBanner] = useState<{ label: string; tone: string } | null>(null);
  const [adminStatus, setAdminStatus] = useState<string | null>(null);

  useEffect(() => {
    let active = true;
    async function load() {
      try {
        const list = await apiFetch<MatchSummary[]>("/api/matches");
        if (!active) return;
        setMatches(list);
        const snap = list.find((m) => m.id === matchId) || list[0];
        if (!snap) return;
        setMatch(snap);

        const recentSince = Math.max(0, snap.seq - 24);
        const [ballsRes, chatRes, lbRes, sumRes] = await Promise.all([
          apiFetch<{ balls: BallMessage[] }>(`/api/matches/${snap.id}/balls?since=${recentSince}`),
          apiFetch<{ messages: ChatMessageView[] }>(`/api/matches/${snap.id}/chat`),
          apiFetch<{ leaderboard: LeaderboardEntry[] }>(`/api/matches/${snap.id}/leaderboard`),
          apiFetch<{ summaries: InningsSummaryView[] }>(`/api/matches/${snap.id}/summary`)
        ]);
        if (!active) return;
        setBalls([...ballsRes.balls].reverse());
        setChat(chatRes.messages);
        setLeaderboard(lbRes.leaderboard);
        setSummaries(sumRes.summaries || []);
        setInitialSeq(snap.seq);
      } catch (err) {
        if (!active) return;
        // Offline PWA fallback: open last saved scorecard clearly labelled with its timestamp.
        try {
          const raw = localStorage.getItem("krikbuzz:offlineScorecard");
          if (raw) {
            const cached = JSON.parse(raw) as { scorecard: ScorecardResponse; savedAt: string };
            setScorecard(cached.scorecard);
            setMatch(cached.scorecard.match);
            setOfflineUpdatedAt(cached.savedAt);
            setTab("scorecard");
            return;
          }
        } catch {
          // ignore
        }
        setError(err instanceof Error ? err.message : "Failed to load match");
      }
    }
    load();
    return () => { active = false; };
  }, [matchId]);

  useEffect(() => {
    if (tab === "scorecard" || tab === "live") {
      apiFetch<ScorecardResponse>(`/api/matches/${matchId}/scorecard`)
        .then((sc) => {
          setScorecard(sc);
          setMatch(sc.match);
          setOfflineUpdatedAt(null);
          try {
            localStorage.setItem(
              "krikbuzz:offlineScorecard",
              JSON.stringify({ scorecard: sc, savedAt: new Date().toISOString() })
            );
          } catch {
            // ignore quota errors
          }
        })
        .catch(() => {});
    }
    if (tab === "leaderboard") {
      setLeaderboardLoading(true);
      apiFetch<{ leaderboard: LeaderboardEntry[] }>(`/api/matches/${matchId}/leaderboard`)
        .then((r) => setLeaderboard(r.leaderboard))
        .catch(() => {})
        .finally(() => setLeaderboardLoading(false));
    }
  }, [tab, matchId, match?.seq]);

  const handleBall = useCallback((ball: BallMessage) => {
    setBalls((prev) => {
      if (prev.some((b) => b.seq === ball.seq)) return prev;
      return [ball, ...prev].slice(0, 60);
    });
    const isLegal = ball.extraType !== "wide" && ball.extraType !== "no-ball";
    setMatch((prev) => {
      if (!prev) return prev;
      const newInningsOrGame = prev.gameNo !== ball.gameNo || prev.innings !== ball.innings;
      const nextStrip = newInningsOrGame
        ? [ballLabel(ball)]
        : [...(prev.currentOverBalls || []), ballLabel(ball)];
      const trimmed = ball.ballInOver === 6 && isLegal ? [] : nextStrip.slice(-8);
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
      setBurstBanner({ label: "WICKET!", tone: "wicket" });
      setAnnouncement(`Wicket! ${ball.batter} is out. Score ${ball.score.runs} for ${ball.score.wickets}.`);
      window.setTimeout(() => setBurstBanner(null), 1800);
    } else if (ball.runs === 6) {
      setBurstBanner({ label: "SIX!", tone: "six" });
      window.setTimeout(() => setBurstBanner(null), 1500);
    } else if (ball.runs === 4) {
      setBurstBanner({ label: "FOUR!", tone: "four" });
      window.setTimeout(() => setBurstBanner(null), 1300);
    } else if (ball.ballInOver === 6 && isLegal) {
      setAnnouncement(`End of over ${ball.over}. Score ${ball.score.runs} for ${ball.score.wickets}.`);
    }
  }, []);

  const handleEvent = useCallback((msg: Record<string, unknown>) => {
    if (msg.type === "commentary" && typeof msg.ballSeq === "number" && typeof msg.commentary === "string") {
      setBalls((prev) =>
        prev.map((b) =>
          b.seq === msg.ballSeq
            ? { ...b, commentary: String(msg.commentary), commentarySource: String(msg.commentarySource || b.commentarySource) }
            : b
        )
      );
    } else if (msg.type === "leaderboard" && Array.isArray(msg.leaderboard)) {
      setLeaderboard(msg.leaderboard as LeaderboardEntry[]);
    } else if (msg.type === "chat" && msg.message) {
      const m = msg.message as ChatMessageView;
      setChat((prev) => (prev.some((x) => x.id === m.id) ? prev : [...prev, m].slice(-80)));
    } else if (msg.type === "summary" && msg.summary) {
      const s = msg.summary as InningsSummaryView;
      setSummaries((prev) => [s, ...prev].slice(0, 6));
    }
  }, []);

  const connection = useMatchSocket({
    matchId,
    initialSeq,
    onBall: handleBall,
    onPresence: setViewers,
    onEvent: handleEvent
  });

  function onAuthSuccess(newToken: string, newUser: AuthUser) {
    setToken(newToken);
    setUser(newUser);
    setShowAuth(false);
    try {
      localStorage.setItem("krikbuzz:token", newToken);
      localStorage.setItem("krikbuzz:user", JSON.stringify(newUser));
    } catch {
      // ignore
    }
  }

  function logout() {
    setToken(null);
    setUser(null);
    try {
      localStorage.removeItem("krikbuzz:token");
      localStorage.removeItem("krikbuzz:user");
    } catch {
      // ignore
    }
    if (tab === "admin") setTab("live");
  }

  async function adminBowlOne() {
    if (!token) return;
    setAdminStatus("Bowling…");
    try {
      const b = await apiFetch<BallMessage>(`/api/matches/${matchId}/simulate`, { method: "POST" }, token);
      handleBall(b);
      setAdminStatus(`Bowled seq #${b.seq}: ${b.commentary}`);
    } catch (err) {
      setAdminStatus(err instanceof Error ? err.message : "Failed to bowl");
    }
  }

  const tabs: Array<{ id: Tab; label: string }> = [
    { id: "live", label: "Live" },
    { id: "scorecard", label: "Scorecard" },
    { id: "predict", label: "Predict" },
    { id: "leaderboard", label: "Leaderboard" },
    { id: "chat", label: "Chat" },
    { id: "ask", label: "Ask" },
    { id: "matches", label: "Matches" },
    ...(user?.role === "admin" ? [{ id: "admin" as Tab, label: "Admin" }] : [])
  ];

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
          <span className="badge hide-xs">{viewers} watching</span>
          {user ? (
            <button type="button" className="btn-ghost btn-sm" onClick={logout}>
              {user.name} · Sign out
            </button>
          ) : (
            <button type="button" className="btn-primary btn-sm" onClick={() => setShowAuth(true)}>
              Log in
            </button>
          )}
        </div>
      </header>

      <main className="shell">
        <div className="sr-only" aria-live="polite">{announcement}</div>

        {burstBanner && (
          <div className={`burst-toast ${burstBanner.tone}`} role="status">
            {burstBanner.label}
          </div>
        )}

        {error && <p className="error-box" role="alert">Could not load match: {error}</p>}
        {!match && !error && <p className="muted">Loading live match…</p>}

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

              {(match.striker || match.currentBowler) && (
                <div className="crease-row">
                  <span>{match.striker}*</span>
                  {match.nonStriker && <span className="muted">{match.nonStriker}</span>}
                  {match.currentBowler && <span className="muted">Bowl: {match.currentBowler}</span>}
                </div>
              )}

              <div className="over-strip" aria-label="Current over">
                <span className="team-label">Over:</span>
                {(match.currentOverBalls || []).length === 0 ? (
                  <span className="team-label">New over…</span>
                ) : (
                  match.currentOverBalls.map((lbl, i) => (
                    <span key={i} className={pillClass(lbl)}>{lbl}</span>
                  ))
                )}
              </div>

              {match.lastResult && <div className="meta-grid"><span>Prev: {match.lastResult}</span></div>}
            </section>

            <nav className="tab-bar" role="tablist" aria-label="Match sections">
              {tabs.map((t) => (
                <button
                  key={t.id}
                  type="button"
                  role="tab"
                  aria-selected={tab === t.id}
                  className={`tab-btn ${tab === t.id ? "active" : ""}`}
                  onClick={() => setTab(t.id)}
                >
                  {t.label}
                </button>
              ))}
            </nav>

            <div className="tab-panel">
              {tab === "live" && (
                <section className="feed" aria-label="Ball by ball commentary">
                  {balls.length === 0 ? (
                    <div className="card"><p className="muted">Waiting for the first delivery (every 2.5 seconds)…</p></div>
                  ) : (
                    balls.map((ball) => {
                      const tone = ball.wicket ? "wicket" : ball.runs === 6 ? "six" : ball.runs === 4 ? "four" : "";
                      return (
                        <article key={ball.seq} className={`ball-card ${tone}`}>
                          <div className="ball-left">
                            <div className="ball-over">{ball.over - 1}.{ball.ballInOver}</div>
                            <span className={pillClass(ballLabel(ball))}>{ballLabel(ball)}</span>
                          </div>
                          <div>
                            <div className="ball-commentary">{ball.commentary}</div>
                            <div className="ball-sub">
                              {ball.bowler} to {ball.batter} · {ball.score.runs}/{ball.score.wickets} ({ball.score.overs})
                              {ball.commentarySource && ball.commentarySource !== "template" && (
                                <span className="source-tag">{ball.commentarySource}</span>
                              )}
                            </div>
                          </div>
                        </article>
                      );
                    })
                  )}
                </section>
              )}

              {tab === "matches" && (
                <section className="stack" aria-label="Match list">
                  {matches.map((m) => (
                    <article key={m.id} className="card match-item">
                      <div>
                        <div className="team-label">{m.status.toUpperCase()} · Game #{m.gameNo}</div>
                        <h3>{m.title}</h3>
                        <p className="strong">{m.battingTeam} {m.score.runs}/{m.score.wickets} ({m.score.overs})</p>
                        {m.lastResult && <p className="muted small">{m.lastResult}</p>}
                      </div>
                      <button
                        type="button"
                        className="btn-primary"
                        onClick={() => { setMatchId(m.id); setTab("live"); }}
                      >
                        Watch Live
                      </button>
                    </article>
                  ))}
                </section>
              )}

              {tab === "scorecard" && (
                <ScorecardView
                  data={scorecard}
                  summaries={summaries}
                  offlineUpdatedAt={offlineUpdatedAt}
                />
              )}

              {tab === "predict" && (
                <PredictView
                  match={match}
                  user={user}
                  token={token}
                  onRequireLogin={() => setShowAuth(true)}
                />
              )}

              {tab === "leaderboard" && (
                <LeaderboardView entries={leaderboard} loading={leaderboardLoading} />
              )}

              {tab === "chat" && (
                <ChatView
                  matchId={match.id}
                  messages={chat}
                  user={user}
                  token={token}
                  onRequireLogin={() => setShowAuth(true)}
                  onSent={(m) => setChat((prev) => (prev.some((x) => x.id === m.id) ? prev : [...prev, m]))}
                />
              )}

              {tab === "ask" && (
                <AskView
                  matchId={match.id}
                  user={user}
                  token={token}
                  onRequireLogin={() => setShowAuth(true)}
                />
              )}

              {tab === "admin" && user?.role === "admin" && (
                <section className="card stack">
                  <h3>Admin Simulator Controls</h3>
                  <p className="muted small">Bowl one delivery immediately using the locked simulator path.</p>
                  <div>
                    <button type="button" className="btn-primary" onClick={adminBowlOne}>
                      Bowl 1 Ball Now
                    </button>
                  </div>
                  {adminStatus && <p className="ok-box" role="status">{adminStatus}</p>}
                </section>
              )}
            </div>
          </>
        )}
      </main>

      {showAuth && (
        <AuthModal onSuccess={onAuthSuccess} onClose={() => setShowAuth(false)} />
      )}
    </>
  );
}
