import type { LeaderboardEntry } from "../types";

export function LeaderboardView({ entries, loading }: { entries: LeaderboardEntry[]; loading: boolean }) {
  return (
    <section className="card">
      <h3>Live Leaderboard</h3>
      {loading && entries.length === 0 ? (
        <p className="muted">Loading leaderboard…</p>
      ) : entries.length === 0 ? (
        <p className="muted">No scored predictions yet. Make a pick in the Predict tab to be first on the board!</p>
      ) : (
        <div className="table-wrap">
          <table>
            <thead>
              <tr>
                <th className="num">#</th>
                <th>Fan</th>
                <th className="num">Pts</th>
                <th className="num">Exact</th>
                <th className="num">Scored</th>
              </tr>
            </thead>
            <tbody>
              {entries.map((e) => (
                <tr key={e.userId}>
                  <td className="num strong">{e.rank}</td>
                  <td className="player-name">{e.name}</td>
                  <td className="num strong accent-text">{e.points}</td>
                  <td className="num">{e.exactHits}</td>
                  <td className="num">{e.predictions}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
    </section>
  );
}
