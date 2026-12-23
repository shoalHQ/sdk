/**
 * Shoal's live events in a React Native (or Expo, or React web) app.
 *
 * An app must never hold a Shoal API key: it opens links your backend makes with the server SDK's streamLink,
 * which carry only what you allow (one agent's events, say) and last a minute. The stream asks your backend for a
 * new link each time it connects, passing on the last event id, so nothing is missed.
 */
import { useEffect, useRef, useSyncExternalStore } from "react";
import { streamFromLinks, type LinkSource, type ShoalEvent, type EventStream } from "@useshoal/sdk";

export { streamFromLinks };
export type { LinkSource, ShoalEvent, StreamLink, EventStream } from "@useshoal/sdk";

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

  constructor(
    private getLink: LinkSource,
    private keep = 100,
  ) {}

  subscribe = (fn: () => void) => {
    this.listeners.add(fn);
    return () => this.listeners.delete(fn);
  };

  getSnapshot = () => this.state;

  /** Opens the stream and reads it until stop(). */
  start() {
    if (this.stream) return;
    const stream = streamFromLinks(
      async (p: { after?: string }) => {
        this.set({ connected: false });
        return this.getLink(p);
      },
      { onConnect: () => this.set({ connected: true, error: null }) },
    );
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
 * Live events in a component. getLink asks your backend for a connect link:
 *
 *     const { events, connected } = useShoalEvents(async ({ after }) => {
 *       const r = await fetch(`https://api.example.com/shoal-link?after=${after ?? ""}`, { headers: { authorization } });
 *       return r.json(); // { url, expires_at } from shoal.streamLink on your server
 *     });
 *
 * The stream opens on mount and closes on unmount. Pass a getLink that doesn't change between renders, or wrap
 * it in useCallback; a new one only takes effect for the next connection.
 */
export function useShoalEvents(getLink: LinkSource, options: { keep?: number; enabled?: boolean } = {}): EventsState {
  const latest = useRef(getLink);
  latest.current = getLink;
  const store = useRef<EventsStore | null>(null);
  if (!store.current) store.current = new EventsStore((p: { after?: string }) => latest.current(p), options.keep ?? 100);
  const enabled = options.enabled ?? true;
  useEffect(() => {
    if (!enabled) return;
    const s = store.current!;
    s.start();
    return () => s.stop();
  }, [enabled]);
  return useSyncExternalStore(store.current.subscribe, store.current.getSnapshot, store.current.getSnapshot);
}
