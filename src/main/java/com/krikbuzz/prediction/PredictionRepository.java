package com.krikbuzz.prediction;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;

@Repository
public class PredictionRepository {
    private final JdbcTemplate jdbc;

    public PredictionRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record PendingRow(long id, long userId, String bucket) {}

    public PredictionDtos.PredictionView insert(
            long userId, String matchId, int gameNo, int innings, int overNo, String bucket
    ) {
        return jdbc.queryForObject("""
                INSERT INTO predictions (user_id, match_id, game_no, innings, over_no, bucket, status, points)
                VALUES (?, ?, ?, ?, ?, ?, 'pending', 0)
                RETURNING id, match_id, game_no, innings, over_no, bucket, status, actual_runs, actual_bucket, points, created_at
                """,
                (rs, rowNum) -> mapView(rs),
                userId, matchId, gameNo, innings, overNo, bucket
        );
    }

    public List<PendingRow> findPendingForOver(String matchId, int gameNo, int innings, int overNo) {
        return jdbc.query("""
                SELECT id, user_id, bucket
                FROM predictions
                WHERE match_id = ? AND game_no = ? AND innings = ? AND over_no = ? AND status = 'pending'
                """,
                (rs, rowNum) -> new PendingRow(rs.getLong("id"), rs.getLong("user_id"), rs.getString("bucket")),
                matchId, gameNo, innings, overNo
        );
    }

    public void markScored(long id, int actualRuns, String actualBucket, int points) {
        jdbc.update("""
                UPDATE predictions
                SET status = 'scored', actual_runs = ?, actual_bucket = ?, points = ?, scored_at = NOW()
                WHERE id = ? AND status = 'pending'
                """,
                actualRuns, actualBucket, points, id
        );
    }

    public record PendingGroup(String matchId, int gameNo, int innings, int overNo) {}

    public List<PendingGroup> findDistinctPendingGroups() {
        return jdbc.query("""
                SELECT DISTINCT match_id, game_no, innings, over_no
                FROM predictions
                WHERE status = 'pending'
                ORDER BY match_id, game_no, innings, over_no
                """,
                (rs, rowNum) -> new PendingGroup(
                        rs.getString("match_id"),
                        rs.getInt("game_no"),
                        rs.getInt("innings"),
                        rs.getInt("over_no")
                )
        );
    }

    public int[] sumBallsForOver(String matchId, int gameNo, int innings, int overNo) {
        return jdbc.queryForObject("""
                SELECT COUNT(*)::int AS cnt, COALESCE(SUM(runs + extras), 0)::int AS total_runs
                FROM balls
                WHERE match_id = ? AND game_no = ? AND innings = ? AND over_no = ?
                """,
                (rs, rowNum) -> new int[]{rs.getInt("cnt"), rs.getInt("total_runs")},
                matchId, gameNo, innings, overNo
        );
    }

    public int voidOver(String matchId, int gameNo, int innings, int overNo) {
        return jdbc.update("""
                UPDATE predictions
                SET status = 'void', points = 0, scored_at = NOW()
                WHERE match_id = ? AND game_no = ? AND innings = ? AND over_no = ? AND status = 'pending'
                """,
                matchId, gameNo, innings, overNo
        );
    }

    public int voidUnplayedOvers(String matchId, int gameNo, int innings, int lastPlayedOverNo) {
        return jdbc.update("""
                UPDATE predictions
                SET status = 'void', points = 0, scored_at = NOW()
                WHERE match_id = ? AND game_no = ? AND innings = ? AND over_no > ? AND status = 'pending'
                """,
                matchId, gameNo, innings, lastPlayedOverNo
        );
    }

    public List<PredictionDtos.PredictionView> findByUser(String matchId, long userId, int limit) {
        return jdbc.query("""
                SELECT id, match_id, game_no, innings, over_no, bucket, status, actual_runs, actual_bucket, points, created_at
                FROM predictions
                WHERE match_id = ? AND user_id = ?
                ORDER BY created_at DESC, id DESC
                LIMIT ?
                """,
                (rs, rowNum) -> mapView(rs),
                matchId, userId, limit
        );
    }

    public List<PredictionDtos.LeaderboardEntry> findLeaderboard(String matchId, int limit) {
        var rows = jdbc.query("""
                SELECT u.id AS user_id,
                       u.name AS name,
                       COALESCE(SUM(p.points), 0) AS total_points,
                       COUNT(*) FILTER (WHERE p.status = 'scored' AND p.points = 10) AS exact_hits,
                       COUNT(*) FILTER (WHERE p.status = 'scored') AS scored_count
                FROM predictions p
                JOIN app_users u ON u.id = p.user_id
                WHERE p.match_id = ?
                GROUP BY u.id, u.name
                ORDER BY total_points DESC, exact_hits DESC, scored_count ASC, u.id ASC
                LIMIT ?
                """,
                (rs, rowNum) -> new Object[]{
                        rs.getLong("user_id"),
                        rs.getString("name"),
                        rs.getInt("total_points"),
                        rs.getInt("exact_hits"),
                        rs.getInt("scored_count")
                },
                matchId, limit
        );
        List<PredictionDtos.LeaderboardEntry> result = new ArrayList<>(rows.size());
        int rank = 1;
        for (Object[] r : rows) {
            result.add(new PredictionDtos.LeaderboardEntry(
                    rank++,
                    (Long) r[0],
                    (String) r[1],
                    (Integer) r[2],
                    (Integer) r[3],
                    (Integer) r[4]
            ));
        }
        return result;
    }

    private PredictionDtos.PredictionView mapView(java.sql.ResultSet rs) throws java.sql.SQLException {
        Timestamp ts = rs.getTimestamp("created_at");
        return new PredictionDtos.PredictionView(
                rs.getLong("id"),
                rs.getString("match_id"),
                rs.getInt("game_no"),
                rs.getInt("innings"),
                rs.getInt("over_no"),
                rs.getString("bucket"),
                rs.getString("status"),
                (Integer) rs.getObject("actual_runs"),
                rs.getString("actual_bucket"),
                rs.getInt("points"),
                ts == null ? "" : ts.toInstant().toString()
        );
    }
}
