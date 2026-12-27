import { useEffect, useState, type FormEvent } from "react";
import { apiFetch } from "../api";
import type { AuthUser, MatchSummary, PredictionView } from "../types";

interface Props {
  match: MatchSummary;
  user: AuthUser | null;
  token: string | null;
  onRequireLogin: () => void;
}

const BUCKETS = ["0-5", "6-10", "11+"] as const;

export function PredictView({ match, user, token, onRequireLogin }: Props) {
  const completedOvers = Number((match.score.overs || "0.0").split(".")[0]);
  const suggestedOver = Math.min(20, completedOvers + 2);
  const [innings, setInnings] = useState<number>(match.innings);
  const [over, setOver] = useState<number>(suggestedOver);
  const [bucket, setBucket] = useState<string>("6-10");
  const [history, setHistory] = useState<PredictionView[]>([]);
  const [loading, setLoading] = useState(false);
  const [message, setMessage] = useState<{ kind: "ok" | "err"; text: string } | null>(null);

  useEffect(() => {
    if (!token) {
      setHistory([]);
      return;
    }
    apiFetch<PredictionView[]>(`/api/matches/${match.id}/predictions/me`, {}, token)
      .then(setHistory)
      .catch(() => {});
  }, [match.id, token, match.seq]);

  async function submit(e: FormEvent) {
    e.preventDefault();
    if (!user || !token) {
      onRequireLogin();
      return;
    }
    setLoading(true);
    setMessage(null);
    try {
      const targetGameNo = match.innings === 2 && innings === 1 ? match.gameNo + 1 : match.gameNo;
      const created = await apiFetch<PredictionView>(
        `/api/matches/${match.id}/predictions`,
        { method: "POST", body: JSON.stringify({ innings, over, bucket, gameNo: targetGameNo }) },
        token
      );
      setHistory((prev) => [created, ...prev]);
      setMessage({
        kind: "ok",
        text: `Locked in: Game #${created.gameNo}, Innings ${created.innings}, Over ${created.over} → ${created.bucket} runs.`
      });
    } catch (err) {
      setMessage({ kind: "err", text: err instanceof Error ? err.message : "Could not save prediction" });
    } finally {
      setLoading(false);
    }
  }

  return (
    <div className="stack">
      <section className="card">
        <h3>Predict Over Runs</h3>
        <p className="muted small">
          Exact bucket: <strong>10 pts</strong> · Adjacent bucket: <strong>3 pts</strong> · Opposite: <strong>0 pts</strong>.
          Overs lock the moment the first delivery (even a wide) is bowled.
        </p>

        {!user ? (
          <div className="empty-box">
            <p className="muted">Log in to make predictions and climb the leaderboard.</p>
            <button type="button" className="btn-primary" onClick={onRequireLogin}>Log in / Sign up</button>
          </div>
        ) : (
          <form onSubmit={submit} className="stack">
            <div className="form-row">
              <label className="field">
                <span>Innings</span>
                <select value={innings} onChange={(e) => setInnings(Number(e.target.value))}>
                  <option value={1}>Innings 1 {match.innings === 2 ? "(Next Game)" : ""}</option>
                  <option value={2}>Innings 2</option>
                </select>
              </label>
              <label className="field">
                <span>Over (1–20)</span>
                <input
                  type="number"
                  min={1}
                  max={20}
                  value={over}
                  onChange={(e) => setOver(Number(e.target.value))}
                />
              </label>
            </div>

            <fieldset className="bucket-group">
              <legend>Total runs in over (including extras)</legend>
              <div className="bucket-grid">
                {BUCKETS.map((b) => (
                  <button
                    key={b}
                    type="button"
                    className={`bucket-btn ${bucket === b ? "active" : ""}`}
                    aria-pressed={bucket === b}
                    onClick={() => setBucket(b)}
                  >
                    {b} runs
                  </button>
                ))}
              </div>
            </fieldset>

            {message && (
              <p className={message.kind === "ok" ? "ok-box" : "error-box"} role="status">
                {message.text}
              </p>
            )}

            <button type="submit" className="btn-primary" disabled={loading}>
              {loading ? "Submitting…" : "Submit Prediction"}
            </button>
          </form>
        )}
      </section>

      {user && (
        <section className="card">
          <h3>Your Prediction History</h3>
          {history.length === 0 ? (
            <p className="muted">No predictions yet for this match.</p>
          ) : (
            <div className="table-wrap">
              <table>
                <thead>
                  <tr>
                    <th>Over</th>
                    <th>Pick</th>
                    <th>Actual</th>
                    <th>Status</th>
                    <th className="num">Pts</th>
                  </tr>
                </thead>
                <tbody>
                  {history.map((p) => (
                    <tr key={p.id}>
                      <td>G{p.gameNo} I{p.innings}.{p.over}</td>
                      <td>{p.bucket}</td>
                      <td>{p.actualBucket ? `${p.actualBucket} (${p.actualRuns})` : "—"}</td>
                      <td><span className={`status-tag ${p.status}`}>{p.status}</span></td>
                      <td className="num strong">{p.points}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}
        </section>
      )}
    </div>
  );
}
