import type { BatterStat, BowlerStat, FallOfWicket, InningsSummaryView, ScorecardResponse } from "../types";

function formatOversFromBalls(balls: number): string {
  return `${Math.floor(balls / 6)}.${balls % 6}`;
}

function BattingTable({ batters }: { batters: BatterStat[] }) {
  const active = batters.filter((b) => b.balls > 0 || b.out || b.runs > 0);
  if (active.length === 0) {
    return <p className="muted">No batting stats yet.</p>;
  }
  return (
    <div className="table-wrap">
      <table>
        <thead>
          <tr>
            <th>Batter</th>
            <th className="num">R</th>
            <th className="num">B</th>
            <th className="num">4s</th>
            <th className="num">6s</th>
            <th className="num">SR</th>
          </tr>
        </thead>
        <tbody>
          {active.map((b) => {
            const sr = b.balls > 0 ? ((b.runs * 100) / b.balls).toFixed(1) : "0.0";
            return (
              <tr key={b.name}>
                <td>
                  <div className="player-name">{b.name}</div>
                  <div className="muted small">{b.out ? b.dismissal || "out" : "not out"}</div>
                </td>
                <td className="num strong">{b.runs}</td>
                <td className="num">{b.balls}</td>
                <td className="num">{b.fours}</td>
                <td className="num">{b.sixes}</td>
                <td className="num">{sr}</td>
              </tr>
            );
          })}
        </tbody>
      </table>
    </div>
  );
}

function BowlingTable({ bowlers }: { bowlers: BowlerStat[] }) {
  const active = bowlers.filter((bw) => bw.legalBalls > 0 || bw.runsConceded > 0 || bw.wickets > 0);
  if (active.length === 0) {
    return <p className="muted">No bowling stats yet.</p>;
  }
  return (
    <div className="table-wrap">
      <table>
        <thead>
          <tr>
            <th>Bowler</th>
            <th className="num">O</th>
            <th className="num">R</th>
            <th className="num">W</th>
            <th className="num">ECON</th>
          </tr>
        </thead>
        <tbody>
          {active.map((bw) => {
            const econ = bw.legalBalls > 0 ? ((bw.runsConceded * 6) / bw.legalBalls).toFixed(2) : "0.00";
            return (
              <tr key={bw.name}>
                <td className="player-name">{bw.name}</td>
                <td className="num">{formatOversFromBalls(bw.legalBalls)}</td>
                <td className="num">{bw.runsConceded}</td>
                <td className="num strong">{bw.wickets}</td>
                <td className="num">{econ}</td>
              </tr>
            );
          })}
        </tbody>
      </table>
    </div>
  );
}

function FowStrip({ fow }: { fow: FallOfWicket[] }) {
  if (fow.length === 0) return null;
  return (
    <p className="muted small">
      <strong>Fall of wickets:</strong>{" "}
      {fow.map((f) => `${f.wicketNo}-${f.runs} (${f.batter}, ${f.overs})`).join(" · ")}
    </p>
  );
}

export function ScorecardView({
  data,
  summaries,
  offlineUpdatedAt
}: {
  data: ScorecardResponse | null;
  summaries: InningsSummaryView[];
  offlineUpdatedAt: string | null;
}) {
  if (!data) {
    return <div className="card"><p className="muted">Loading scorecard…</p></div>;
  }
  return (
    <div className="stack">
      {offlineUpdatedAt && (
        <div className="ok-box" role="status">
          Offline snapshot — Last updated {new Date(offlineUpdatedAt).toLocaleString()}
        </div>
      )}

      {summaries.length > 0 && (
        <section className="card">
          <div className="card-head">
            <h3>Innings Summary</h3>
            <span className="source-tag">{summaries[0].source}</span>
          </div>
          <p className="muted small">
            Game #{summaries[0].gameNo}, Innings {summaries[0].innings} — {summaries[0].battingTeam} {summaries[0].runs}/{summaries[0].wickets} ({summaries[0].overs})
          </p>
          <ul className="summary-list">
            {summaries[0].highlights.map((h, i) => (
              <li key={i}>{h}</li>
            ))}
          </ul>
        </section>
      )}

      <section className="card">
        <div className="card-head">
          <h3>{data.match.battingTeam} — Innings {data.match.innings}</h3>
          <span className="pill">{data.match.score.runs}/{data.match.score.wickets} ({data.match.score.overs})</span>
        </div>
        <BattingTable batters={data.batting} />
        <p className="muted small">
          <strong>Extras:</strong> {data.extras} · <strong>Partnership:</strong> {data.partnershipRuns} ({data.partnershipBalls})
        </p>
        <FowStrip fow={data.fallOfWickets} />
        <h4>Bowling — {data.match.bowlingTeam}</h4>
        <BowlingTable bowlers={data.bowling} />
      </section>

      {data.innings1 && (
        <section className="card">
          <div className="card-head">
            <h3>{data.innings1.battingTeam} — Innings 1</h3>
            <span className="pill">{data.innings1.runs}/{data.innings1.wickets} ({data.innings1.overs})</span>
          </div>
          <BattingTable batters={data.innings1.batting} />
          <p className="muted small"><strong>Extras:</strong> {data.innings1.extras}</p>
          <FowStrip fow={data.innings1.fallOfWickets} />
          <h4>Bowling — {data.innings1.bowlingTeam}</h4>
          <BowlingTable bowlers={data.innings1.bowling} />
        </section>
      )}
    </div>
  );
}
