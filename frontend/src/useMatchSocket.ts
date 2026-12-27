import { useEffect, useRef, useState } from "react";
import type { BallMessage, ConnectionState } from "./types";

interface UseMatchSocketOptions {
  matchId: string;
  initialSeq: number | null;
  onBall: (ball: BallMessage) => void;
  onPresence?: (viewers: number) => void;
  onEvent?: (msg: Record<string, unknown>) => void;
}

export function useMatchSocket({
  matchId,
  initialSeq,
  onBall,
  onPresence,
  onEvent
}: UseMatchSocketOptions): ConnectionState {
  const [status, setStatus] = useState<ConnectionState>("reconnecting");
  const lastSeqRef = useRef<number>(0);
  const seenSeqsRef = useRef<Set<number>>(new Set());
  const callbacksRef = useRef({ onBall, onPresence, onEvent });
  callbacksRef.current = { onBall, onPresence, onEvent };

  useEffect(() => {
    if (initialSeq === null) {
      return;
    }
    lastSeqRef.current = Math.max(lastSeqRef.current, initialSeq);
    let stopped = false;
    let attempt = 0;
    let ws: WebSocket | null = null;
    let reconnectTimer: number | null = null;
    let heartbeatTimer: number | null = null;

    const storageKey = `krikbuzz:lastSeq:${matchId}`;
    try {
      localStorage.setItem(storageKey, String(lastSeqRef.current));
    } catch {
      // Ignore storage errors in private mode.
    }

    function connect() {
      if (stopped) return;
      const proto = window.location.protocol === "https:" ? "wss:" : "ws:";
      const url = `${proto}//${window.location.host}/ws?matchId=${encodeURIComponent(matchId)}&since=${lastSeqRef.current}`;
      setStatus(attempt === 0 ? "reconnecting" : "reconnecting");
      ws = new WebSocket(url);

      ws.addEventListener("open", () => {
        attempt = 0;
        setStatus("live");
        if (heartbeatTimer) window.clearInterval(heartbeatTimer);
        heartbeatTimer = window.setInterval(() => {
          if (ws && ws.readyState === WebSocket.OPEN) {
            ws.send(JSON.stringify({ type: "ping" }));
          }
        }, 20_000);
      });

      ws.addEventListener("message", (evt) => {
        let msg: Record<string, unknown>;
        try {
          msg = JSON.parse(evt.data);
        } catch {
          return;
        }
        if (msg.type === "ball") {
          const ball = msg as unknown as BallMessage;
          if (seenSeqsRef.current.has(ball.seq)) {
            return;
          }
          seenSeqsRef.current.add(ball.seq);
          if (seenSeqsRef.current.size > 400) {
            // Keep memory bounded while preventing recent duplicates.
            const oldest = seenSeqsRef.current.values().next().value;
            if (oldest !== undefined) seenSeqsRef.current.delete(oldest);
          }
          if (ball.seq > lastSeqRef.current) {
            lastSeqRef.current = ball.seq;
            try {
              localStorage.setItem(storageKey, String(ball.seq));
            } catch {
              // ignore
            }
          }
          callbacksRef.current.onBall(ball);
        } else if (msg.type === "presence" && typeof msg.viewers === "number") {
          callbacksRef.current.onPresence?.(msg.viewers);
        } else {
          callbacksRef.current.onEvent?.(msg);
        }
      });

      ws.addEventListener("close", () => {
        if (heartbeatTimer) {
          window.clearInterval(heartbeatTimer);
          heartbeatTimer = null;
        }
        if (stopped) return;
        attempt++;
        setStatus(navigator.onLine ? "reconnecting" : "offline");
        // Exponential backoff capped at 15s plus random jitter so clients don't stampede.
        const base = Math.min(15_000, 600 * Math.pow(2, Math.min(attempt, 5)));
        const jitter = Math.floor(Math.random() * 600);
        reconnectTimer = window.setTimeout(connect, base + jitter);
      });

      ws.addEventListener("error", () => {
        setStatus(navigator.onLine ? "reconnecting" : "offline");
      });
    }

    const onOffline = () => setStatus("offline");
    const onOnline = () => {
      if (ws && ws.readyState === WebSocket.CLOSED) connect();
    };
    window.addEventListener("offline", onOffline);
    window.addEventListener("online", onOnline);

    connect();

    return () => {
      stopped = true;
      window.removeEventListener("offline", onOffline);
      window.removeEventListener("online", onOnline);
      if (heartbeatTimer) window.clearInterval(heartbeatTimer);
      if (reconnectTimer) window.clearTimeout(reconnectTimer);
      ws?.close(1000, "unmount");
    };
  }, [matchId, initialSeq]);

  return status;
}
