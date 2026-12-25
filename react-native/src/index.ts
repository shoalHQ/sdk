/**
 * Shoal's live events in a React Native (or Expo, or React web) app.
 *
 * An app must never hold a Shoal API key. Your backend gives it either:
 *  - a computer session (shoal.computerSession there): the app follows and answers that computer's agent
 *    (useAgentRun) and sees what it shows the person, live (useShoalEvents(computer)); or
 *  - stream links (shoal.streamLink there): live events only, scoped to what you allow.
 */
import { useCallback, useEffect, useRef, useState, useSyncExternalStore } from "react";
import {
  APP_EVENTS,
  AppComputer,
  connectComputer,
  streamFromLinks,
  type LinkSource,
  type Run,
  type Message,
  type SessionSource,
  type ShoalEvent,
  type EventStream,
} from "@useshoal/sdk";

export { streamFromLinks, connectComputer, AppComputer, APP_EVENTS };
export type { LinkSource, SessionSource, ComputerSession, ShoalEvent, StreamLink, EventStream, Run, RunEvent, Question, StreamEvent } from "@useshoal/sdk";

export type EventsState = {
  /** The latest events, oldest first, at most `keep` of them. */
  events: ShoalEvent[];
  /** The newest event, or null before the first. */
  last: ShoalEvent | null;
  /** True while a connection is open. */
  connected: boolean;
  /** Why the stream stopped for good (your backend refused a link, say), or null. */
  error: unknown;
};

const EMPTY: EventsState = { events: [], last: null, connected: false, error: null };

/** The state behind useShoalEvents, usable without React: subscribe() and getSnapshot(). */
export class EventsStore {
  private state: EventsState = EMPTY;
  private listeners = new Set<() => void>();
  private stream: EventStream | null = null;

  private open: (onConnect: () => void) => EventStream;

  /** source: a link source (your backend's stream links) or a computer on a session. */
  constructor(
    source: LinkSource | AppComputer,
    private keep = 100,
  ) {
    this.open =
      source instanceof AppComputer
        ? (onConnect) => source.stream({ onConnect })
        : (onConnect) =>
            streamFromLinks(async (p: { after?: string }) => {
              this.set({ connected: false });
              return source(p);
            }, { onConnect });
  }

  subscribe = (fn: () => void) => {
    this.listeners.add(fn);
    return () => this.listeners.delete(fn);
  };

  getSnapshot = () => this.state;

  /** Opens the stream and reads it until stop(). */
  start() {
    if (this.stream) return;
    const stream = this.open(() => this.set({ connected: true, error: null }));
    this.stream = stream;
    void (async () => {
      try {
        for await (const e of stream) {
          const events = [...this.state.events, e];
          this.set({ events: events.length > this.keep ? events.slice(events.length - this.keep) : events, last: e });
        }
      } catch (error) {
        this.set({ error, connected: false });
      }
    })();
  }

  stop() {
    this.stream?.close();
    this.stream = null;
    this.set({ connected: false });
  }

  private set(patch: Partial<EventsState>) {
    this.state = { ...this.state, ...patch };
    for (const fn of this.listeners) fn();
  }
}

/**
 * Live events in a component, from a computer on a session (see useShoalComputer) or from your backend's stream
 * links:
 *
 *     const pc = useShoalComputer("agent-0042", getSession);
 *     const { events, connected } = useShoalEvents(pc);
 *
 *     // or, events only:
 *     const { events } = useShoalEvents(async ({ after }) => (await fetch(`/shoal-link?after=${after ?? ""}`)).json());
 *
 * The stream opens on mount and closes on unmount. A new link source only takes effect for the next connection.
 */
export function useShoalEvents(source: LinkSource | AppComputer, options: { keep?: number; enabled?: boolean } = {}): EventsState {
  const latest = useRef(source);
  latest.current = source;
  const store = useRef<EventsStore | null>(null);
  if (!store.current) {
    store.current = new EventsStore(
      source instanceof AppComputer ? source : (p: { after?: string }) => (latest.current as LinkSource)(p),
      options.keep ?? 100,
    );
  }
  const enabled = options.enabled ?? true;
  useEffect(() => {
    if (!enabled) return;
    const s = store.current!;
    s.start();
    return () => s.stop();
  }, [enabled]);
  return useSyncExternalStore(store.current.subscribe, store.current.getSnapshot, store.current.getSnapshot);
}

/**
 * One computer, with sessions from your backend (shoal.computerSession there). The same object for the life of
 * the component; it asks for a new session when the current one nears its end.
 *
 *     const pc = useShoalComputer("agent-0042", async () => (await fetch("/my-backend/shoal-session")).json());
 */
/**
 * The computer for a screen. Pass `fetch` from "expo/fetch" to see replies as they are written (useAgentRun's
 * `draft`): React Native's built-in fetch can't read a stream as it arrives.
 */
export function useShoalComputer(agentId: string, getSession: SessionSource, options: { baseUrl?: string; fetch?: typeof fetch } = {}): AppComputer {
  const latest = useRef(getSession);
  latest.current = getSession;
  const ref = useRef<{ id: string; pc: AppComputer } | null>(null);
  if (!ref.current || ref.current.id !== agentId) {
    ref.current = { id: agentId, pc: connectComputer(agentId, () => latest.current(), options) };
  }
  return ref.current.pc;
}

export type AgentRunState = {
  /** The run, refreshed as it moves; null before start(). */
  run: Run | null;
  /**
   * What the person should see, as it happens: agent.said, agent.question, agent.needs_approval, agent.sent, then
   * agent.answered or agent.failed. Never its tool calls.
   */
  steps: ShoalEvent[];
  /**
   * After open(): the conversation so far, that run and the runs it carries on from, oldest first. Each message says
   * who it is from ("person", "agent" or "shoal") and its type ("message", "question", "approval" or "status"); notes
   * to the agent, its helpers and its tool calls are left out. Empty after start() or followUp().
   */
  history: Message[];
  /**
   * The reply the agent is writing now, as it comes; "" between replies. Show it under steps until agent.said brings
   * the whole text. Needs a fetch that can stream (useShoalComputer's fetch option); otherwise it stays "".
   */
  draft: string;
  /** True from start() until the run stops or waits on the person (a question or an approval). */
  busy: boolean;
  error: unknown;
  /** Start a run. `files` are paths on the computer, such as a photo uploaded with `pc.files.upload`. */
  start: (input: string, files?: string[]) => Promise<void>;
  /** Opens an earlier run, from pc.agent.runs(), to show it and carry on: reply, message and followUp act on it. */
  open: (runId: string) => Promise<void>;
  /** Carries on the conversation from the current run. */
  followUp: (input: string, files?: string[]) => Promise<void>;
  message: (text: string, files?: string[]) => Promise<void>;
  /** Answers the question it asked (agent.question): by id, or the only one waiting. */
  reply: (answer: string, question?: string) => Promise<void>;
  approve: (approval?: string, reason?: string) => Promise<void>;
  deny: (approval?: string, reason?: string) => Promise<void>;
  cancel: () => Promise<void>;
};

/**
 * Shoal's agent on one computer, for a chat screen: start a run, show what it says and sends, answer its
 * questions and approvals.
 *
 *     const pc = useShoalComputer("agent-0042", getSession);
 *     const { run, steps, busy, start, reply, approve } = useAgentRun(pc);
 *     // start("Book a table for two"); render steps; when run.state === "question", reply(answer);
 *     // when it is "approval", approve() or deny()
 */
export function useAgentRun(pc: AppComputer): AgentRunState {
  const [run, setRun] = useState<Run | null>(null);
  const [steps, setSteps] = useState<ShoalEvent[]>([]);
  const [history, setHistory] = useState<Message[]>([]);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<unknown>(null);
  const current = useRef<Run | null>(null);
  const [draft, setDraft] = useState("");

  // The reply as the model writes it, while the run works. The stream stops when the run waits on the person, and
  // starts again once it is busy again.
  const runId = run?.id;
  useEffect(() => {
    const r = current.current;
    if (!busy || !r || r.id !== runId) return;
    const ctl = new AbortController();
    void (async () => {
      try {
        for await (const e of r.stream({ signal: ctl.signal })) {
          if (ctl.signal.aborted) return;
          if (e.type === "text" && e.thread === "main") setDraft((d) => d + e.text);
          else if (e.type === "step" && e.thread === "main" && e.step.kind === "assistant") setDraft("");
        }
      } catch {
        // No streaming fetch, or the stream broke: the steps still come from the live events.
      }
    })();
    return () => ctl.abort();
  }, [busy, runId]);

  // One live stream of the computer's agent steps, kept to the current run.
  useEffect(() => {
    const stream = pc.stream({ types: [...APP_EVENTS] });
    let stopped = false;
    void (async () => {
      try {
        for await (const e of stream) {
          const r = current.current;
          if (stopped || !r || (e.data as { run?: string })?.run !== r.id) continue;
          setSteps((s) => [...s, e]);
          // These change the run's state; what it says and sends doesn't.
          if (e.type !== "agent.said" && e.type !== "agent.sent") {
            await r.refresh().catch(() => undefined);
            setRun(Object.assign(Object.create(Object.getPrototypeOf(r)), r));
            setBusy(!r.finished && r.state !== "approval" && r.state !== "question");
          }
        }
      } catch (e) {
        if (!stopped) setError(e);
      }
    })();
    return () => {
      stopped = true;
      stream.close();
    };
  }, [pc]);

  const track = useCallback(async (go: () => Promise<Run>) => {
    setError(null);
    setBusy(true);
    try {
      const r = await go();
      current.current = r;
      setSteps([]);
      setHistory([]);
      setDraft("");
      setRun(r);
      setBusy(!r.finished && r.state !== "approval" && r.state !== "question");
    } catch (e) {
      setError(e);
      setBusy(false);
    }
  }, []);

  const act = useCallback(async (fn: (r: Run) => Promise<unknown>) => {
    const r = current.current;
    if (!r) return;
    try {
      await fn(r);
      setRun(Object.assign(Object.create(Object.getPrototypeOf(r)), r));
      setBusy(!r.finished && r.state !== "approval" && r.state !== "question");
    } catch (e) {
      setError(e);
    }
  }, []);

  return {
    run,
    steps,
    history,
    draft,
    busy,
    error,
    start: (input, files) => track(() => pc.agent.run(input, { files })),
    open: async (runId) => {
      await track(() => pc.agent.getRun(runId));
      const r = current.current;
      if (!r || r.id !== runId) return;
      try {
        const { messages } = await r.conversation();
        if (current.current === r) setHistory(messages);
      } catch (e) {
        setError(e);
      }
    },
    followUp: (input, files) => track(() => (current.current ? current.current.followUp(input, { files }) : pc.agent.run(input, { files }))),
    message: (text, files) => act((r) => r.message(text, { files })),
    reply: (answer, question) => act((r) => r.reply(question ?? null, answer)),
    approve: (approval, reason) => act((r) => r.approve(approval, reason)),
    deny: (approval, reason) => act((r) => r.deny(approval, reason)),
    cancel: () => act((r) => r.cancel()),
  };
}
