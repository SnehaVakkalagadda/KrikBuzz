import { useState, type FormEvent } from "react";
import { apiFetch } from "../api";
import type { AuthUser } from "../types";

interface Props {
  matchId: string;
  user: AuthUser | null;
  token: string | null;
  onRequireLogin: () => void;
}

const QUICK_QUESTIONS = [
  "What is the current score?",
  "Who is the top scorer?",
  "Who is the top wicket taker?",
  "How many sixes and fours?",
  "What is the best over?",
  "Current partnership?",
  "Last 6 balls?"
];

interface SpeechRecognitionLike {
  lang: string;
  interimResults: boolean;
  maxAlternatives: number;
  start: () => void;
  onresult: ((event: { results: ArrayLike<ArrayLike<{ transcript: string }>> }) => void) | null;
  onerror: (() => void) | null;
  onend: (() => void) | null;
}

export function AskView({ matchId, user, token, onRequireLogin }: Props) {
  const [question, setQuestion] = useState("");
  const [answer, setAnswer] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [loading, setLoading] = useState(false);
  const [listening, setListening] = useState(false);

  const speechCtor =
    typeof window !== "undefined"
      ? ((window as unknown as Record<string, unknown>).SpeechRecognition ||
          (window as unknown as Record<string, unknown>).webkitSpeechRecognition)
      : null;

  async function askQuestion(q: string) {
    if (!user || !token) {
      onRequireLogin();
      return;
    }
    const trimmed = q.trim();
    if (!trimmed) return;
    setQuestion(trimmed);
    setLoading(true);
    setError(null);
    try {
      const res = await apiFetch<{ answer: string }>(
        `/api/matches/${matchId}/ask`,
        { method: "POST", body: JSON.stringify({ question: trimmed }) },
        token
      );
      setAnswer(res.answer);
    } catch (err) {
      setError(err instanceof Error ? err.message : "Could not answer question");
    } finally {
      setLoading(false);
    }
  }

  function handleSubmit(e: FormEvent) {
    e.preventDefault();
    askQuestion(question);
  }

  function startVoice() {
    if (!speechCtor) return;
    const Recognition = speechCtor as new () => SpeechRecognitionLike;
    const rec = new Recognition();
    rec.lang = "en-US";
    rec.interimResults = false;
    rec.maxAlternatives = 1;
    setListening(true);
    rec.onresult = (event) => {
      const spoken = event.results?.[0]?.[0]?.transcript;
      if (spoken) {
        setQuestion(spoken);
        askQuestion(spoken);
      }
    };
    rec.onerror = () => setListening(false);
    rec.onend = () => setListening(false);
    rec.start();
  }

  return (
    <section className="card stack">
      <h3>Ask the Match</h3>
      <p className="muted small">
        Answers are computed strictly from live match facts using allowlisted intents — never invented stats.
      </p>

      {!user ? (
        <div className="empty-box">
          <p className="muted">Log in to ask live match questions.</p>
          <button type="button" className="btn-primary" onClick={onRequireLogin}>Log in / Sign up</button>
        </div>
      ) : (
        <>
          <div className="chip-row">
            {QUICK_QUESTIONS.map((q) => (
              <button
                key={q}
                type="button"
                className="chip"
                onClick={() => askQuestion(q)}
              >
                {q}
              </button>
            ))}
          </div>

          <form onSubmit={handleSubmit} className="inline-form">
            <label className="sr-only" htmlFor="ask-input">Ask a question about the match</label>
            <input
              id="ask-input"
              type="text"
              maxLength={300}
              value={question}
              onChange={(e) => setQuestion(e.target.value)}
              placeholder="Ask about score, bowlers, overs, extras…"
            />
            {Boolean(speechCtor) && (
              <button
                type="button"
                className="btn-ghost"
                onClick={startVoice}
                aria-label="Ask by voice"
              >
                {listening ? "Listening…" : "Voice"}
              </button>
            )}
            <button type="submit" className="btn-primary" disabled={loading || !question.trim()}>
              {loading ? "…" : "Ask"}
            </button>
          </form>

          {error && <p className="error-box" role="alert">{error}</p>}
          {answer && (
            <div className="answer-box" role="status">
              <div className="team-label">Match Answer</div>
              <p>{answer}</p>
            </div>
          )}
        </>
      )}
    </section>
  );
}
