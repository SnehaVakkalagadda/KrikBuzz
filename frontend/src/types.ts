export interface Score {
  runs: number;
  wickets: number;
  overs: string;
  runRate: number;
  target: number | null;
}

export interface MatchSummary {
  id: string;
  title: string;
  status: string;
  teamA: string;
  teamB: string;
  gameNo: number;
  innings: number;
  seq: number;
  battingTeam: string;
  bowlingTeam: string;
  striker: string | null;
  nonStriker: string | null;
  currentBowler: string | null;
  score: Score;
  currentOverBalls: string[];
  lastResult: string | null;
  updatedAt: string;
}

export interface BallMessage {
  type: "ball";
  seq: number;
  matchId: string;
  gameNo: number;
  innings: number;
  over: number;
  ballInOver: number;
  batter: string;
  bowler: string;
  runs: number;
  extras: number;
  extraType: string | null;
  wicket: boolean;
  wicketType: string | null;
  score: Score;
  commentary: string;
  commentarySource?: string;
  ts: string;
}

export type ConnectionState = "live" | "reconnecting" | "offline";
