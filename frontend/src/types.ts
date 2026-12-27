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

export interface BatterStat {
  name: string;
  runs: number;
  balls: number;
  fours: number;
  sixes: number;
  out: boolean;
  dismissal: string | null;
}

export interface BowlerStat {
  name: string;
  legalBalls: number;
  runsConceded: number;
  wickets: number;
}

export interface FallOfWicket {
  wicketNo: number;
  runs: number;
  overs: string;
  batter: string;
}

export interface InningsSnapshot {
  battingTeam: string;
  bowlingTeam: string;
  runs: number;
  wickets: number;
  overs: string;
  runRate: number;
  extras: number;
  batting: BatterStat[];
  bowling: BowlerStat[];
  fallOfWickets: FallOfWicket[];
}

export interface ScorecardResponse {
  match: MatchSummary;
  batting: BatterStat[];
  bowling: BowlerStat[];
  fallOfWickets: FallOfWicket[];
  extras: number;
  partnershipRuns: number;
  partnershipBalls: number;
  innings1: InningsSnapshot | null;
}

export interface AuthUser {
  id: number;
  email: string;
  name: string;
  role: "fan" | "admin";
}

export interface PredictionView {
  id: number;
  matchId: string;
  gameNo: number;
  innings: number;
  over: number;
  bucket: string;
  status: string;
  actualRuns: number | null;
  actualBucket: string | null;
  points: number;
  createdAt: string;
}

export interface LeaderboardEntry {
  rank: number;
  userId: number;
  name: string;
  points: number;
  exactHits: number;
  predictions: number;
}

export interface ChatMessageView {
  id: number;
  matchId: string;
  userId: number;
  userName: string;
  text: string;
  createdAt: string;
}

export interface InningsSummaryView {
  matchId: string;
  gameNo: number;
  innings: number;
  battingTeam: string;
  runs: number;
  wickets: number;
  overs: string;
  highlights: string[];
  source: string;
  createdAt: string;
}

export type ConnectionState = "live" | "reconnecting" | "offline";
