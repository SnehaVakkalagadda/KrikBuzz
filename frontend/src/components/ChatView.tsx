import { useState, type FormEvent } from "react";
import { apiFetch } from "../api";
import type { AuthUser, ChatMessageView } from "../types";

interface Props {
  matchId: string;
  messages: ChatMessageView[];
  user: AuthUser | null;
  token: string | null;
  onRequireLogin: () => void;
  onSent: (msg: ChatMessageView) => void;
}

export function ChatView({ matchId, messages, user, token, onRequireLogin, onSent }: Props) {
  const [text, setText] = useState("");
  const [sending, setSending] = useState(false);
  const [error, setError] = useState<string | null>(null);

  async function submit(e: FormEvent) {
    e.preventDefault();
    if (!user || !token) {
      onRequireLogin();
      return;
    }
    const trimmed = text.trim();
    if (!trimmed) return;
    setSending(true);
    setError(null);
    try {
      const saved = await apiFetch<ChatMessageView>(
        `/api/matches/${matchId}/chat`,
        { method: "POST", body: JSON.stringify({ text: trimmed }) },
        token
      );
      onSent(saved);
      setText("");
    } catch (err) {
      setError(err instanceof Error ? err.message : "Could not send message");
    } finally {
      setSending(false);
    }
  }

  return (
    <section className="card stack">
      <div className="card-head">
        <h3>Fan Chat</h3>
        <span className="muted small">5 msgs / 10s · Moderated</span>
      </div>

      <div className="chat-list" aria-live="polite" aria-label="Chat messages">
        {messages.length === 0 ? (
          <p className="muted">No messages yet. Start the cheer!</p>
        ) : (
          messages.map((m) => (
            <div key={m.id} className="chat-item">
              <div className="chat-meta">
                <strong>{m.userName}</strong>
                <span className="muted small">
                  {new Date(m.createdAt).toLocaleTimeString([], { hour: "2-digit", minute: "2-digit" })}
                </span>
              </div>
              {/* Rendered strictly as plain text node to prevent XSS */}
              <p className="chat-text">{m.text}</p>
            </div>
          ))
        )}
      </div>

      {!user ? (
        <div className="empty-box">
          <p className="muted">Log in to join the live chat.</p>
          <button type="button" className="btn-primary" onClick={onRequireLogin}>Log in / Sign up</button>
        </div>
      ) : (
        <form onSubmit={submit} className="stack">
          <div className="inline-form">
            <label className="sr-only" htmlFor="chat-input">Chat message</label>
            <input
              id="chat-input"
              type="text"
              maxLength={300}
              value={text}
              onChange={(e) => setText(e.target.value)}
              placeholder="Say something about the match…"
            />
            <button type="submit" className="btn-primary" disabled={sending || !text.trim()}>
              {sending ? "…" : "Send"}
            </button>
          </div>
          <div className="muted small">{text.length}/300</div>
          {error && <p className="error-box" role="alert">{error}</p>}
        </form>
      )}
    </section>
  );
}
