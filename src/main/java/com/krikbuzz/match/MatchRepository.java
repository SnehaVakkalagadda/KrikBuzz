package com.krikbuzz.match;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

@Repository
public class MatchRepository {
    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;

    public MatchRepository(JdbcTemplate jdbc, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
    }

    public void insertMatchIfAbsent(CricketSimulatorEngine.MatchRow row) {
        jdbc.update("""
                INSERT INTO matches (
                    id, title, status, team_a, team_b, game_no, innings, seq,
                    runs, wickets, legal_balls, target, batting_team, bowling_team,
                    striker, non_striker, current_bowler, previous_bowler, state_json, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NOW())
                ON CONFLICT (id) DO NOTHING
                """,
                row.id(), row.title(), row.status(), row.teamA(), row.teamB(),
                row.gameNo(), row.innings(), row.seq(), row.runs(), row.wickets(),
                row.legalBalls(), row.target(), row.battingTeam(), row.bowlingTeam(),
                row.striker(), row.nonStriker(), row.currentBowler(), row.previousBowler(),
                toJson(row.state())
        );
    }

    public List<MatchDtos.MatchSummary> findAllSummaries() {
        return jdbc.query("""
                SELECT id, title, status, team_a, team_b, game_no, innings, seq,
                       runs, wickets, legal_balls, target, batting_team, bowling_team,
                       striker, non_striker, current_bowler, state_json, updated_at
                FROM matches
                ORDER BY id ASC
                """, (rs, rowNum) -> {
            MatchState state = fromJson(rs.getString("state_json"));
            int legalBalls = rs.getInt("legal_balls");
            int runs = rs.getInt("runs");
            int wickets = rs.getInt("wickets");
            Integer target = (Integer) rs.getObject("target");
            BallMessage.Score score = new BallMessage.Score(
                    runs, wickets, CricketRules.formatOvers(legalBalls),
                    CricketRules.calculateRunRate(runs, legalBalls), target
            );
            Timestamp updated = rs.getTimestamp("updated_at");
            return new MatchDtos.MatchSummary(
                    rs.getString("id"),
                    rs.getString("title"),
                    rs.getString("status"),
                    rs.getString("team_a"),
                    rs.getString("team_b"),
                    rs.getInt("game_no"),
                    rs.getInt("innings"),
                    rs.getLong("seq"),
                    rs.getString("batting_team"),
                    rs.getString("bowling_team"),
                    rs.getString("striker"),
                    rs.getString("non_striker"),
                    rs.getString("current_bowler"),
                    score,
                    state.currentOverBalls == null ? List.of() : List.copyOf(state.currentOverBalls),
                    state.lastResult,
                    updated == null ? Instant.now().toString() : updated.toInstant().toString()
            );
        });
    }

    public Optional<CricketSimulatorEngine.MatchRow> findById(String matchId) {
        var list = jdbc.query(matchSelectSql("WHERE id = ?"), matchRowMapper(), matchId);
        return list.stream().findFirst();
    }

    public Optional<CricketSimulatorEngine.MatchRow> findByIdForUpdate(String matchId) {
        var list = jdbc.query(matchSelectSql("WHERE id = ? FOR UPDATE"), matchRowMapper(), matchId);
        return list.stream().findFirst();
    }

    public void updateMatch(CricketSimulatorEngine.MatchRow row) {
        jdbc.update("""
                UPDATE matches
                SET status = ?, game_no = ?, innings = ?, seq = ?,
                    runs = ?, wickets = ?, legal_balls = ?, target = ?,
                    batting_team = ?, bowling_team = ?,
                    striker = ?, non_striker = ?, current_bowler = ?, previous_bowler = ?,
                    state_json = ?, updated_at = NOW()
                WHERE id = ?
                """,
                row.status(), row.gameNo(), row.innings(), row.seq(),
                row.runs(), row.wickets(), row.legalBalls(), row.target(),
                row.battingTeam(), row.bowlingTeam(),
                row.striker(), row.nonStriker(), row.currentBowler(), row.previousBowler(),
                toJson(row.state()),
                row.id()
        );
    }

    public void insertBall(BallMessage ball, boolean isLegal) {
        jdbc.update("""
                INSERT INTO balls (
                    match_id, seq, game_no, innings, over_no, ball_in_over, is_legal,
                    batter, bowler, runs, extras, extra_type, wicket, wicket_type,
                    score_runs, score_wickets, score_overs, score_run_rate, score_target,
                    commentary, commentary_source, created_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                ps -> {
                    ps.setString(1, ball.matchId());
                    ps.setLong(2, ball.seq());
                    ps.setInt(3, ball.gameNo());
                    ps.setInt(4, ball.innings());
                    ps.setInt(5, ball.over());
                    ps.setInt(6, ball.ballInOver());
                    ps.setBoolean(7, isLegal);
                    ps.setString(8, ball.batter());
                    ps.setString(9, ball.bowler());
                    ps.setInt(10, ball.runs());
                    ps.setInt(11, ball.extras());
                    if (ball.extraType() == null) ps.setNull(12, Types.VARCHAR);
                    else ps.setString(12, ball.extraType());
                    ps.setBoolean(13, ball.wicket());
                    if (ball.wicketType() == null) ps.setNull(14, Types.VARCHAR);
                    else ps.setString(14, ball.wicketType());
                    ps.setInt(15, ball.score().runs());
                    ps.setInt(16, ball.score().wickets());
                    ps.setString(17, ball.score().overs());
                    ps.setDouble(18, ball.score().runRate());
                    if (ball.score().target() == null) ps.setNull(19, Types.INTEGER);
                    else ps.setInt(19, ball.score().target());
                    ps.setString(20, ball.commentary());
                    ps.setString(21, ball.commentarySource() == null ? "template" : ball.commentarySource());
                    ps.setTimestamp(22, Timestamp.from(Instant.parse(ball.ts())));
                }
        );
    }

    public List<BallMessage> findBallsSince(String matchId, long sinceSeq) {
        return jdbc.query("""
                SELECT match_id, seq, game_no, innings, over_no, ball_in_over,
                       batter, bowler, runs, extras, extra_type, wicket, wicket_type,
                       score_runs, score_wickets, score_overs, score_run_rate, score_target,
                       commentary, commentary_source, created_at
                FROM balls
                WHERE match_id = ? AND seq > ?
                ORDER BY seq ASC
                """, ballRowMapper(), matchId, sinceSeq);
    }

    public List<BallMessage> findBallsSincePaged(String matchId, long sinceSeq, int limit) {
        return jdbc.query("""
                SELECT match_id, seq, game_no, innings, over_no, ball_in_over,
                       batter, bowler, runs, extras, extra_type, wicket, wicket_type,
                       score_runs, score_wickets, score_overs, score_run_rate, score_target,
                       commentary, commentary_source, created_at
                FROM balls
                WHERE match_id = ? AND seq > ?
                ORDER BY seq ASC
                LIMIT ?
                """, ballRowMapper(), matchId, sinceSeq, limit);
    }

    public List<BallMessage> findBallsBetweenPaged(String matchId, long afterExclusive, long beforeExclusive, int limit) {
        return jdbc.query("""
                SELECT match_id, seq, game_no, innings, over_no, ball_in_over,
                       batter, bowler, runs, extras, extra_type, wicket, wicket_type,
                       score_runs, score_wickets, score_overs, score_run_rate, score_target,
                       commentary, commentary_source, created_at
                FROM balls
                WHERE match_id = ? AND seq > ? AND seq < ?
                ORDER BY seq ASC
                LIMIT ?
                """, ballRowMapper(), matchId, afterExclusive, beforeExclusive, limit);
    }

    public List<BallMessage> findRecentBalls(String matchId, int limit) {
        return jdbc.query("""
                SELECT * FROM (
                    SELECT match_id, seq, game_no, innings, over_no, ball_in_over,
                           batter, bowler, runs, extras, extra_type, wicket, wicket_type,
                           score_runs, score_wickets, score_overs, score_run_rate, score_target,
                           commentary, commentary_source, created_at
                    FROM balls
                    WHERE match_id = ?
                    ORDER BY seq DESC
                    LIMIT ?
                ) recent ORDER BY seq ASC
                """, ballRowMapper(), matchId, limit);
    }

    public void updateBallCommentary(String matchId, long seq, String commentary, String source) {
        jdbc.update(
                "UPDATE balls SET commentary = ?, commentary_source = ? WHERE match_id = ? AND seq = ?",
                commentary, source, matchId, seq
        );
    }

    /** Deletes balls older than retentionHours, strictly excluding the active game_no. */
    public int deleteExpiredBalls(int retentionHours) {
        return jdbc.update("""
                DELETE FROM balls b
                USING matches m
                WHERE b.match_id = m.id
                  AND b.game_no < m.game_no
                  AND b.created_at < NOW() - make_interval(hours => ?)
                """, retentionHours);
    }

    public boolean tryAcquireLease(String leaseName, String holderId, int leaseSeconds) {
        int updated = jdbc.update("""
                INSERT INTO simulator_lease (lease_name, holder_id, expires_at, updated_at)
                VALUES (?, ?, NOW() + make_interval(secs => ?), NOW())
                ON CONFLICT (lease_name) DO UPDATE
                SET holder_id = EXCLUDED.holder_id,
                    expires_at = EXCLUDED.expires_at,
                    updated_at = NOW()
                WHERE simulator_lease.holder_id = EXCLUDED.holder_id
                   OR simulator_lease.expires_at < NOW()
                """, leaseName, holderId, leaseSeconds);
        return updated > 0;
    }

    private String matchSelectSql(String suffix) {
        return """
                SELECT id, title, status, team_a, team_b, game_no, innings, seq,
                       runs, wickets, legal_balls, target, batting_team, bowling_team,
                       striker, non_striker, current_bowler, previous_bowler, state_json
                FROM matches
                """ + " " + suffix;
    }

    private RowMapper<CricketSimulatorEngine.MatchRow> matchRowMapper() {
        return (rs, rowNum) -> new CricketSimulatorEngine.MatchRow(
                rs.getString("id"),
                rs.getString("title"),
                rs.getString("status"),
                rs.getString("team_a"),
                rs.getString("team_b"),
                rs.getInt("game_no"),
                rs.getInt("innings"),
                rs.getLong("seq"),
                rs.getInt("runs"),
                rs.getInt("wickets"),
                rs.getInt("legal_balls"),
                (Integer) rs.getObject("target"),
                rs.getString("batting_team"),
                rs.getString("bowling_team"),
                rs.getString("striker"),
                rs.getString("non_striker"),
                rs.getString("current_bowler"),
                rs.getString("previous_bowler"),
                fromJson(rs.getString("state_json"))
        );
    }

    private RowMapper<BallMessage> ballRowMapper() {
        return (rs, rowNum) -> new BallMessage(
                "ball",
                rs.getLong("seq"),
                rs.getString("match_id"),
                rs.getInt("game_no"),
                rs.getInt("innings"),
                rs.getInt("over_no"),
                rs.getInt("ball_in_over"),
                rs.getString("batter"),
                rs.getString("bowler"),
                rs.getInt("runs"),
                rs.getInt("extras"),
                rs.getString("extra_type"),
                rs.getBoolean("wicket"),
                rs.getString("wicket_type"),
                new BallMessage.Score(
                        rs.getInt("score_runs"),
                        rs.getInt("score_wickets"),
                        rs.getString("score_overs"),
                        rs.getDouble("score_run_rate"),
                        (Integer) rs.getObject("score_target")
                ),
                rs.getString("commentary"),
                rs.getString("commentary_source"),
                rs.getTimestamp("created_at").toInstant().toString()
        );
    }

    private String toJson(MatchState state) {
        try {
            return objectMapper.writeValueAsString(state);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize match state", e);
        }
    }

    private MatchState fromJson(String json) {
        try {
            return objectMapper.readValue(json, MatchState.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to deserialize match state", e);
        }
    }
}
