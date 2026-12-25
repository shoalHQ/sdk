/**
 * Shoal: give each of your agents its own computer.
 *
 *   const shoal = new Shoal(); // reads SHOAL_API_KEY
 *   const pc = await shoal.computer("agent-0042", { blueprint: "bookkeeper" });
 *
 * No dependencies; works wherever fetch and Web Crypto exist (Node 18+, Bun, Deno, Workers).
 */

export const VERSION = "0.3.10";
const DEFAULT_BASE_URL = "https://dev.useshoal.com/api/v1";


/* ───────── Errors ───────── */

export class ShoalError extends Error {
  constructor(
    message: string,
    readonly status?: number,
    readonly code?: string,
    readonly body?: unknown,
  ) {
    super(message);
    this.name = new.target.name;
  }
}
/** The API key is missing, wrong or revoked (401). */
export class AuthenticationError extends ShoalError {}
/** Something in the request isn't valid (400). */
export class InvalidRequestError extends ShoalError {}
/** The computer, blueprint, secret or path doesn't exist (404). */
export class NotFoundError extends ShoalError {}
/** The request clashes with the computer's state, for example upgrading while it runs (409). */
export class ConflictError extends ShoalError {}
/** Shoal or the computer refused the change, for example a run while the agent is off (422). */
export class RefusedError extends ShoalError {}
/** Shoal can't do this right now (503). Safe to try again later. */
export class NotAvailableError extends ShoalError {}
/** Shoal couldn't be reached. */
export class APIConnectionError extends ShoalError {}
/** A callback's signature didn't match, or it was too old. */
export class SignatureError extends ShoalError {}

const byStatus: Record<number, typeof ShoalError> = {
  400: InvalidRequestError,
  401: AuthenticationError,
  404: NotFoundError,
  409: ConflictError,
  422: RefusedError,
  503: NotAvailableError,
};

function errorFor(status: number, body: unknown) {
  const err = (body as { error?: { code?: string; message?: string } } | null)
    ?.error;
  const Cls = byStatus[status] ?? ShoalError;
  return new Cls(
    err?.message ?? `Shoal answered ${status}`,
    status,
    err?.code,
    body,
  );
}

/* ───────── Transport ───────── */

type Options = {
  /** Defaults to the SHOAL_API_KEY environment variable. */
  apiKey?: string;
  /** Defaults to SHOAL_BASE_URL, then Shoal's API. */
  baseUrl?: string;
  /** Per-request timeout in ms. Default 30 000. */
  timeout?: number;
  /** Retries for requests that are safe to repeat. Default 2. */
  maxRetries?: number;
  fetch?: typeof fetch;
  /**
   * The WebSocket class for live events (shoal.stream). Defaults to the global one: Node 22 and later, Deno,
   * Bun and browsers have it. On Node 18 or 20, pass the one from the ws package.
   */
  WebSocket?: WebSocketClass;
};

/** What the SDK needs of a WebSocket class: the standard one, or ws's. */
export type WebSocketClass = new (url: string) => {
  readyState: number;
  onopen: ((ev: unknown) => void) | null;
  onmessage: ((ev: { data: unknown }) => void) | null;
  onclose: ((ev: unknown) => void) | null;
  onerror: ((ev: unknown) => void) | null;
  send(data: string): void;
  close(code?: number, reason?: string): void;
};

const env = (name: string): string | undefined =>
  (globalThis as { process?: { env?: Record<string, string | undefined> } })
    .process?.env?.[name];
const sleep = (ms: number) => new Promise((r) => setTimeout(r, ms));
const backoff = (attempt: number) =>
  Math.min(8000, 500 * 2 ** attempt) * (0.5 + Math.random() / 2);
const clean = <T extends object>(o: T) =>
  Object.fromEntries(
    Object.entries(o).filter(([, v]) => v !== undefined),
  ) as Partial<T>;
const seg = encodeURIComponent;

class Transport {
  readonly base: string;
  WebSocket?: WebSocketClass;
  constructor(
    public apiKey: string,
    base: string,
    private timeout: number,
    private maxRetries: number,
    private fetcher: typeof fetch,
  ) {
    this.base = base.replace(/\/+$/, "");
  }

  async request<T>(
    method: string,
    path: string,
    opts: {
      body?: unknown;
      query?: Record<string, string | number | undefined>;
      retry?: boolean;
      /** Bytes to send as the body, in place of JSON. */
      bytes?: Uint8Array | ArrayBuffer | Blob;
      /** Answer with the body's bytes instead of parsing JSON. */
      raw?: boolean;
      /** Replaces the client's timeout for this request, in ms: a browser action may wait on the page. */
      timeoutMs?: number;
    } = {},
  ): Promise<T> {
    const retry = opts.retry ?? ["GET", "PUT", "DELETE"].includes(method);
    const attempts = retry ? this.maxRetries + 1 : 1;
    const q = Object.entries(opts.query ?? {}).filter(
      ([, v]) => v !== undefined && v !== "",
    );
    const url =
      this.base +
      path +
      (q.length
        ? `?${new URLSearchParams(q.map(([k, v]) => [k, String(v)]))}`
        : "");
    for (let attempt = 0; ; attempt++) {
      let res: Response;
      try {
        res = await this.fetcher(url, {
          method,
          headers: {
            authorization: `Bearer ${this.apiKey}`,
            "user-agent": `shoal-typescript/${VERSION}`,
            ...(opts.body !== undefined
              ? { "content-type": "application/json" }
              : opts.bytes !== undefined
                ? { "content-type": "application/octet-stream" }
                : {}),
          },
          body: opts.body !== undefined ? JSON.stringify(opts.body) : (opts.bytes as BodyInit | undefined),
          signal: AbortSignal.timeout(opts.timeoutMs ?? this.timeout),
        });
      } catch (e) {
        if (attempt + 1 < attempts) {
          await sleep(backoff(attempt));
          continue;
        }
        throw new APIConnectionError(
          `Couldn't reach Shoal: ${e instanceof Error ? e.message : String(e)}`,
        );
      }
      if ([429, 500, 502, 504].includes(res.status) && attempt + 1 < attempts) {
        await sleep(backoff(attempt));
        continue;
      }
      if (res.status === 204) return undefined as T;
      if (opts.raw && res.status < 400) return new Uint8Array(await res.arrayBuffer()) as T;
      const text = await res.text();
      let body: unknown = text;
      try {
        body = JSON.parse(text);
      } catch {}
      if (res.status >= 400) throw errorFor(res.status, body);
      return body as T;
    }
  }

  /** A server-sent event stream: one {event, data} per frame, comments skipped. Ends when the server closes it. */
  async *sse(path: string, after: number, signal?: AbortSignal): AsyncGenerator<{ event: string; data: string }> {
    let res: Response;
    try {
      res = await this.fetcher(`${this.base}${path}?after=${after}`, {
        method: "GET",
        headers: {
          authorization: `Bearer ${this.apiKey}`,
          "user-agent": `shoal-typescript/${VERSION}`,
          accept: "text/event-stream",
          "last-event-id": String(after),
        },
        signal,
      });
    } catch (e) {
      throw new APIConnectionError(`Couldn't reach Shoal: ${e instanceof Error ? e.message : String(e)}`);
    }
    if (res.status < 400 && !res.body) {
      // React Native's built-in fetch can't read an answer as it arrives; Expo's can (fetch from "expo/fetch").
      throw new ShoalError("This fetch can't read a stream as it arrives. Pass one that can as the fetch option, such as fetch from expo/fetch.", res.status, "no_streaming");
    }
    if (res.status >= 400 || !res.body) {
      const text = await res.text();
      let body: unknown = text;
      try {
        body = JSON.parse(text);
      } catch {}
      throw errorFor(res.status, body);
    }
    yield* sseFrames(res.body);
  }
}

/** The frames of a server-sent event stream, whole even when split across chunks or written with CRLF. */
export async function* sseFrames(body: ReadableStream<Uint8Array>): AsyncGenerator<{ event: string; data: string }> {
  const reader = body.getReader();
  const dec = new TextDecoder();
  let buf = "";
  const frame = (raw: string) => {
    let event = "message";
    const data: string[] = [];
    for (const line of raw.split("\n")) {
      if (!line || line.startsWith(":")) continue;
      const at = line.indexOf(":");
      const name = at < 0 ? line : line.slice(0, at);
      const value = at < 0 ? "" : line.slice(at + 1).replace(/^ /, "");
      if (name === "event") event = value;
      else if (name === "data") data.push(value);
    }
    return data.length || event !== "message" ? { event, data: data.join("\n") } : null;
  };
  try {
    for (;;) {
      const { value, done } = await reader.read();
      if (done) break;
      buf += dec.decode(value, { stream: true }).replace(/\r\n?/g, "\n");
      let at: number;
      while ((at = buf.indexOf("\n\n")) >= 0) {
        const f = frame(buf.slice(0, at));
        buf = buf.slice(at + 2);
        if (f) yield f;
      }
    }
    const f = frame((buf + dec.decode()).replace(/\r\n?/g, "\n"));
    if (f) yield f;
  } finally {
    await reader.cancel().catch(() => {});
  }
}

/* ───────── Types ───────── */

export type ComputerData = {
  id: string;
  agent_id: string;
  /** "working" when the agent used a tool in the last two minutes, else "idle". */
  status: "working" | "idle";
  last_active_at: string | null;
  blueprint: string;
  image_version: number | null;
  upgrade_available: boolean;
  labels: string[];
  internet: boolean;
  /** Who its mail may go to, besides people who wrote to it and your team. */
  mail_allow: string[];
  storage_bytes: number;
  metadata: Record<string, unknown>;
  mcp_url: string | null;
  /** The computer's own MCP key: it opens this computer and no other. */
  mcp_key?: string | null;
  /** The computer's RAP address. It carries its own key: keep it private. */
  rap_url: string | null;
  /** Its own callback endpoint; null means the org default. */
  callback_url?: string | null;
  created_at: string | null;
  last_run_at: string | null;
  /** Its public page, endpoint and inbox. Present when the computer is read on its own. */
  addresses?: {
    publish_url: string | null;
    endpoint_url: string | null;
    mail: string | null;
  } | null;
};

export type Secret = {
  name: string;
  kind: "value" | "totp";
  scope: "computer" | "organization";
  updated_at: string | null;
};

export type Blueprint = {
  slug: string;
  description: string;
  tools: string[];
  internet: boolean;
  secret_names: string[];
  image: {
    ready_version: number | null;
    latest_build: {
      version: number;
      status: string;
      note: string | null;
      created_at: string | null;
    } | null;
  };
  init_script?: string;
  created_at: string | null;
  updated_at: string | null;
};

export type ShoalEvent = {
  id: string;
  type: string;
  /** The organization's slug. */
  org: string;
  agent_id: string | null;
  created_at: string;
  data: Record<string, unknown>;
};

export type Usage = {
  month: string;
  closed: boolean;
  usage: {
    gb_seconds: number;
    free_gb_seconds: number;
    billable_gb_seconds: number;
    storage_gb_days: number;
    network_out_gb: number;
    network_in_gb: number;
  };
  cost: {
    compute: number;
    storage: number;
    network: number;
    total: number;
    currency: "usd";
  };
  days?: {
    day: string;
    gb_seconds: number;
    storage_gb: number;
    network_out_gb: number;
    network_in_gb: number;
  }[];
  computers?: {
    agent_id: string;
    deleted: boolean;
    gb_seconds: number;
    storage_gb_days: number;
    network_out_gb: number;
    network_in_gb: number;
  }[];
};

export type Invoice = {
  id: string;
  month: string;
  status: string;
  compute: number;
  storage: number;
  network: number;
  total: number;
  currency: "usd";
  issued_at: string | null;
  paid_at: string | null;
};

export type ComputerOptions = {
  blueprint?: string;
  labels?: string[];
  internet?: boolean;
  metadata?: Record<string, unknown>;
};

/* ───────── Resources ───────── */

export class Secrets {
  constructor(
    private t: Transport,
    private path: string,
  ) {}
  /** Set a secret. The value is never returned by the API. */
  set(name: string, value: string, opts: { kind?: "value" | "totp" } = {}) {
    return this.t.request<Secret>("PUT", `${this.path}/${seg(name)}`, {
      body: { value, kind: opts.kind ?? "value" },
    });
  }
  async list() {
    return (await this.t.request<{ data: Secret[] }>("GET", this.path)).data;
  }
  delete(name: string) {
    return this.t.request<void>("DELETE", `${this.path}/${seg(name)}`);
  }
}

/** Where a computer serves its tools over MCP. Pass it to your agent framework's MCP client. */
export type McpServer = {
  url: string;
  headers: Record<string, string>;
  transport: "streamable_http";
};

export class Computer implements ComputerData {
  id!: string;
  agent_id!: string;
  status!: ComputerData["status"];
  last_active_at!: string | null;
  blueprint!: string;
  image_version!: number | null;
  upgrade_available!: boolean;
  labels!: string[];
  internet!: boolean;
  mail_allow!: string[];
  addresses?: ComputerData["addresses"];
  storage_bytes!: number;
  metadata!: Record<string, unknown>;
  mcp_url!: string | null;
  mcp_key?: string | null;
  rap_url!: string | null;
  callback_url?: string | null;
  created_at!: string | null;
  last_run_at!: string | null;
  /** This computer's secrets. Organization-wide ones show up in list() too. */
  readonly secrets: Secrets;
  /** The agent Shoal runs on this computer: its settings, skills and runs. */
  readonly agent: Agent;
  /**
   * Remote MCP servers this computer can call. Code mode reaches them with mcp.tools() and mcp.call(), whichever
   * agent is connected, and Shoal's agent calls them too. Header values may use {{secret:NAME}}.
   */
  readonly mcpServers: McpServers;
  /** This computer's files: upload(path, data) and download(path). */
  readonly files: Files;
  /** This computer's browser: status(), start(), stop(), liveView(), act(action, fields) and shortcuts. */
  readonly browser: Browser;

  constructor(
    private readonly t: Transport,
    data: ComputerData,
  ) {
    Object.defineProperty(this, "t", { enumerable: false });
    this.load(data);
    this.secrets = new Secrets(t, `${this.path}/secrets`);
    this.agent = new Agent(t, this.path);
    this.mcpServers = new McpServers(t, `${this.path}/mcp-servers`);
    this.files = new Files(t, `${this.path}/files`);
    this.browser = new Browser(t, `${this.path}/browser`);
  }

  private get path() {
    return `/computers/${seg(this.agent_id)}`;
  }

  private load(d: ComputerData) {
    Object.assign(this, d);
    return this;
  }

  async refresh() {
    return this.load(await this.t.request<ComputerData>("GET", this.path));
  }
  /** Change settings: outbound internet and metadata. */
  async update(changes: {
    internet?: boolean;
    metadata?: Record<string, unknown>;
  }) {
    return this.load(
      await this.t.request<ComputerData>("PATCH", this.path, {
        body: clean(changes),
        retry: true,
      }),
    );
  }
  /** Move a computer to its blueprint's newest image. Files and data stay. */
  async upgrade() {
    return this.load(
      await this.t.request<ComputerData>("POST", `${this.path}/upgrade`),
    );
  }
  /** Delete the computer and everything on it. The agent id can be used again afterwards. */
  delete() {
    return this.t.request<void>("DELETE", this.path);
  }
  /** The computer's MCP server, to hand its tools to your agent. */
  /** This computer's events as they happen: see Shoal.stream. */
  stream(opts: Omit<StreamOptions, "agentId"> = {}) {
    return new EventStream(this.t, { ...opts, agentId: this.agent_id });
  }

  mcp(): McpServer {
    if (!this.mcp_url)
      throw new NotAvailableError(
        "This computer isn't serving tools yet. Try again in a moment.",
        503,
        "not_available",
      );
    return {
      url: this.mcp_url,
      // The computer's own key opens this computer only; give an agent that, not your API key.
      headers: { authorization: `Bearer ${this.mcp_key ?? this.t.apiKey}` },
      transport: "streamable_http",
    };
  }
  toJSON(): ComputerData {
    const { secrets: _, agent: __, ...rest } = this as unknown as ComputerData & {
      secrets: unknown;
      agent: unknown;
    };
    return rest;
  }
}

/* ───────── The agent Shoal runs ───────── */

/** A skill: instructions the agent follows for a kind of task. */
export type Skill = {
  /** a–z, 0–9 and -. */
  name: string;
  /** When to use it; the agent picks a skill by this line. */
  description?: string;
  content: string;
  /** Default true. */
  enabled?: boolean;
  /** true: in every run; false (default): read when a task needs it. */
  always?: boolean;
};

/** A remote MCP server the agent and its scripts can call. */
export type RemoteMCPServer = {
  /** What the agent sees its tools under: a–z, 0–9 and _. */
  name: string;
  /** https, Streamable HTTP. */
  url: string;
  /** Values may use {{secret:NAME}}: the computer's secret, else the organization's. */
  headers?: Record<string, string>;
  /** Only these tools; empty means all. */
  tools?: string[];
};
/** A server as read back, with its last check. */
export type RemoteMCPServerStatus = RemoteMCPServer & {
  status: "Ready" | "Unchecked" | "Unreachable" | "Unauthorized" | "Incompatible" | string;
  detail?: string;
  tools_found?: string[];
};

export type AgentSettings = {
  /** openai, google, ...: the organization needs a model key for it. */
  provider: string;
  model: string;
  instructions?: string;
  effort?: "low" | "medium" | "high";
  /** Per run. */
  limits?: { model_calls?: number; work_secs?: number; input_tokens?: number; output_tokens?: number };
  wake_on?: ("mail" | "request")[];
  /** cron in UTC. */
  schedules?: { name: string; cron: string; input: string }[];
  /** Actions a person approves first, such as "browser". */
  ask_before?: string[];
  approval_timeout_secs?: number;
  helpers?: {
    enabled?: boolean;
    max_live?: number;
    background?: boolean;
    model?: string;
    types?: { name: string; description: string; instructions: string; max_steps?: number }[];
  };
  skills?: Skill[];
};

export type AgentInfo = { enabled: boolean; settings: AgentSettings | null; mcp_servers: RemoteMCPServerStatus[] };

export type Approval = { id: string; tool: string | null; action: string | null; args: unknown; expires_at: string | null };
/** A question the agent asked the person and waits on. Answer it with run.reply(question.id, answer). */
export type Question = { id: string; question: string; choices: string[] | null; expires_at: string | null };
export type RunState = "queued" | "running" | "approval" | "question" | "waiting" | "failed" | "cancelled" | (string & {});

/** The events meant for a person, as an app shows them. A stream link for an app carries only these. */
export const APP_EVENTS = [
  "agent.said",
  "agent.question",
  "agent.needs_approval",
  "agent.answered",
  "agent.failed",
  "agent.sent",
] as const;
export type RunData = {
  id: string;
  /** "waiting" means it answered and can be continued. */
  state: RunState;
  answer: string | null;
  error: string | null;
  origin: string | null;
  continued_from: string | null;
  created_at: string | null;
  updated_at: string | null;
  usage: { model_calls?: number; input_tokens?: number; output_tokens?: number; work_secs?: number };
  approvals: Approval[];
  questions: Question[];
  helpers: { id: string; type: string | null; task: string | null; state: string | null; result: string | null; error: string | null }[];
};
/** One step of a run: input, assistant text, a tool call or result, an approval or a state change. */
export type RunEvent = { seq: number; at: number; kind: string; text?: string; name?: string; args?: unknown; [k: string]: unknown };

/**
 * One piece of a live run (Run.stream()). "text": a piece of the reply as the model writes it. "step": a whole step,
 * as events() gives it. The main agent's thread is "main"; a helper's is its id.
 */
export type StreamEvent = { type: "text"; thread: string; text: string } | { type: "step"; thread: string; step: RunEvent };

/**
 * A run as a person should see it: their messages, the agent's replies, its questions and approvals with how they
 * ended, and a status line where it was woken or stopped. Notes to the agent, its helpers and its tool calls are left out.
 */
export type Message = {
  /** Stable across reads: the run and the step. */
  id: string;
  run: string;
  seq: number;
  at: string | null;
  from: "person" | "agent" | "shoal";
  type: "message" | "question" | "approval" | "status";
  /** Always set. */
  text: string;
  question?: { id: string; choices: string[] | null; state: "waiting" | "answered" | "expired"; answer: string | null };
  approval?: { id: string; tool: string | null; action: string | null; state: "waiting" | "approved" | "denied" | "expired" };
  /** On a person's message: the paths of the files it handed the agent, such as a photo. */
  files?: string[];
};

/** A run and the runs it carries on from, oldest first. more: earlier runs were left out. */
export type Conversation = { runs: RunData[]; messages: Message[]; more: boolean };

const FINISHED = new Set(["waiting", "done", "failed", "cancelled"]);

/** The run ended as failed or cancelled. */
export class RunFailedError extends ShoalError {
  constructor(readonly run: Run) {
    super(`Run ${run.id} ${run.state}: ${run.error ?? "no reason given"}`, undefined, run.state);
  }
}
/** The run didn't finish within the time given. */
export class RunTimeoutError extends ShoalError {
  constructor(readonly run: Run) {
    super(`Run ${run.id} is still ${run.state}`, undefined, "timeout");
  }
}

export class Run implements RunData {
  id!: string;
  state!: RunState;
  answer: string | null = null;
  error: string | null = null;
  origin: string | null = null;
  continued_from: string | null = null;
  created_at: string | null = null;
  updated_at: string | null = null;
  usage: RunData["usage"] = {};
  approvals: Approval[] = [];
  questions: Question[] = [];
  helpers: RunData["helpers"] = [];

  constructor(
    private readonly agent: Agent,
    data: Partial<RunData> & { id: string },
  ) {
    Object.defineProperty(this, "agent", { enumerable: false });
    this.load(data);
  }
  private load(d: Partial<RunData>) {
    Object.assign(this, { ...d, approvals: d.approvals ?? [], questions: d.questions ?? [], helpers: d.helpers ?? [], usage: d.usage ?? {} });
    return this;
  }
  private get path() {
    return `${this.agent.runsPath}/${seg(this.id)}`;
  }
  private get t() {
    return this.agent.transport;
  }
  get finished() {
    return FINISHED.has(this.state);
  }
  async refresh() {
    return this.load(await this.t.request<RunData>("GET", this.path));
  }
  /**
   * Wait until the run stops, or stops for a person: an approval or a question. Read `run.answer`, or
   * `run.approvals` and `run.questions` when it waits on someone.
   * Throws RunFailedError if it failed or was cancelled, RunTimeoutError after `timeoutMs`.
   */
  async wait(opts: { timeoutMs?: number; pollMs?: number; throwOnFailure?: boolean } = {}) {
    const { timeoutMs = 600_000, pollMs = 2000, throwOnFailure = true } = opts;
    const deadline = Date.now() + timeoutMs;
    while (!this.finished && this.state !== "approval" && this.state !== "question") {
      if (Date.now() >= deadline) throw new RunTimeoutError(this);
      await sleep(pollMs);
      await this.refresh();
    }
    if (throwOnFailure && (this.state === "failed" || this.state === "cancelled")) throw new RunFailedError(this);
    return this;
  }
  /** The run's steps, oldest first. With `follow` (default), keeps waiting for new ones until the run stops. */
  async *events(opts: { after?: number; follow?: boolean } = {}): AsyncGenerator<RunEvent> {
    let after = opts.after ?? 0;
    const follow = opts.follow ?? true;
    for (;;) {
      const page = await this.t.request<{ events: RunEvent[]; next: number }>("GET", `${this.path}/events`, {
        query: { after, wait: follow ? 20 : 0 },
      });
      for (const e of page.events ?? []) yield e;
      after = page.next ?? after;
      if (!follow) return;
      if (!page.events?.length) {
        await this.refresh();
        if (this.finished) return;
      }
    }
  }
  /**
   * The run live: each step as it happens and, between them, the reply as the model writes it ("text").
   * Text pieces aren't stored: the whole reply still arrives as an "assistant" step. Ends when the run stops or waits
   * for a person (an approval or a question); the run is refreshed, so read its state afterwards.
   */
  async *stream(opts: { after?: number; signal?: AbortSignal } = {}): AsyncGenerator<StreamEvent> {
    let after = opts.after ?? 0;
    for (;;) {
      let waits = false;
      for await (const f of this.t.sse(`${this.path}/events`, after, opts.signal)) {
        if (f.event === "delta") {
          const d = JSON.parse(f.data) as { thread?: string; text?: string };
          yield { type: "text", thread: d.thread || "main", text: d.text ?? "" };
        } else if (f.event === "event") {
          const step = JSON.parse(f.data) as RunEvent;
          after = typeof step.seq === "number" ? step.seq : after;
          yield { type: "step", thread: (step.thread as string) || "main", step };
          // A step that waits for a person: the run waits too, and the stream would idle until they answer.
          if ((step.kind === "approval" || step.kind === "question") && !step.decision && !step.answer) {
            waits = true;
            break;
          }
        } else if (f.event === "end") {
          const e = JSON.parse(f.data || "{}") as { next?: number };
          after = e.next ?? after;
        }
      }
      await this.refresh();
      if (this.finished || this.state === "approval" || this.state === "question") return;
      if (!waits) await sleep(500);
    }
  }
  /** This run as a conversation, oldest first: what a person should see. */
  async messages(): Promise<Message[]> {
    return (await this.t.request<{ messages: Message[] }>("GET", `${this.path}/messages`)).messages;
  }
  /** This run and the runs it carries on from (continued_from), oldest first, as one conversation. */
  conversation(): Promise<Conversation> {
    return this.t.request<Conversation>("GET", `${this.path}/conversation`);
  }
  /** Send the running agent a message; it reads it at its next step. */
  /** Send the running agent a message, with files on the computer if you like; it reads it at its next step. */
  async message(text = "", opts: { files?: string[] } = {}) {
    return this.load(
      await this.t.request<RunData>("POST", `${this.path}/messages`, { body: clean({ input: text, files: opts.files?.length ? opts.files : undefined }) }),
    );
  }
  async cancel() {
    return this.load(await this.t.request<RunData>("POST", `${this.path}/cancel`));
  }
  /**
   * Answer a question the agent asked (agent.question): by its id, or the only one waiting when it is null. When it
   * gave choices, the answer must be one of them. The run carries on from where it waited.
   */
  async reply(question: string | null | undefined, answer: string) {
    let id = question;
    if (!id) {
      if (this.questions.length !== 1)
        throw new ShoalError(`Run ${this.id} has ${this.questions.length} questions waiting; pass the id of one.`);
      id = this.questions[0].id;
    }
    return this.load(await this.t.request<RunData>("POST", `${this.path}/questions/${seg(id)}`, { body: { answer } }));
  }
  /** Approve a waiting step: by id, or the only one waiting. */
  approve(approval?: string, reason?: string) {
    return this.decide("approve", approval, reason);
  }
  deny(approval?: string, reason?: string) {
    return this.decide("deny", approval, reason);
  }
  private async decide(decision: "approve" | "deny", approval?: string, reason?: string) {
    let id = approval;
    if (!id) {
      if (this.approvals.length !== 1)
        throw new ShoalError(`Run ${this.id} has ${this.approvals.length} approvals waiting; pass the id of one.`);
      id = this.approvals[0].id;
    }
    return this.load(
      await this.t.request<RunData>("POST", `${this.path}/approvals/${seg(id)}`, { body: clean({ decision, reason }) }),
    );
  }
  /** Start a new run that carries on from this one's conversation. */
  followUp(text = "", opts: { files?: string[] } = {}) {
    return this.agent.run(text, { continueFrom: this.id, files: opts.files });
  }
  toJSON(): RunData {
    return { ...(this as unknown as RunData) };
  }
}

/**
 * A computer's files: upload bytes, download them. Upload an image, then hand it to the agent with
 * `agent.run(text, { files: [path] })`. With a computer session an app can upload under uploads/ only, and not download.
 */
export class Files {
  constructor(
    private readonly t: Transport,
    private readonly path: string,
  ) {
    Object.defineProperty(this, "t", { enumerable: false });
  }
  /** Write `data` to `path` on the computer, making folders as needed; up to 25 MB. */
  upload(path: string, data: Uint8Array | ArrayBuffer | Blob) {
    return this.t.request<{ path: string; size: number }>("PUT", this.path, { query: { path }, bytes: data });
  }
  download(path: string) {
    return this.t.request<Uint8Array>("GET", this.path, { query: { path }, raw: true });
  }
}

/** The browser as status() gives it. */
export type BrowserStatus = {
  state: "running" | "starting" | "stopping" | "stopped";
  tabs: number;
  controller: "agent" | "person";
  running_since: string | null;
  last_active_at: string | null;
  idle_stop_minutes: number | null;
  memory_bytes: number;
  downloads_bytes: number;
  saved_bytes: number;
  [k: string]: unknown;
};

/** An element to act on: a ref from snapshot(), its text (nth, exact), or a point. */
export type BrowserTarget = { ref?: string; text?: string; nth?: number; exact?: boolean; x?: number; y?: number; tab?: string };

/** The browser's window: a phone's with mobile (touch and a 2× scale by default). */
export type Viewport = { width: number; height: number; mobile?: boolean; touch?: boolean; scale?: number };

/**
 * A page a person can open or embed for 10 minutes, to watch the browser or take control of it. url carries the token in
 * its #fragment; socket_url is the live view WebSocket, for apps that draw it themselves with token.
 */
export type LiveView = {
  url: string;
  socket_url: string;
  token: string;
  mode: "view" | "control";
  expires_at: string | null;
  viewport: Viewport | null;
  /** The browser restarted for a new viewport. */
  restarted: boolean;
};

/** What an app's session may do with the browser: see it, and hand a person the live view. */
export class BrowserView {
  constructor(
    protected readonly t: Transport,
    protected readonly path: string,
  ) {
    Object.defineProperty(this, "t", { enumerable: false });
  }
  /** Whether it runs, its tabs and who is in control. */
  status() {
    return this.t.request<BrowserStatus>("GET", this.path);
  }
  /** A viewport sets the browser's window (a phone's with mobile) and restarts the browser when it changes. */
  liveView(mode: "view" | "control" = "view", opts: { viewport?: Viewport } = {}) {
    return this.t.request<LiveView>("POST", `${this.path}/live_view`, { body: { mode, ...(opts.viewport ? { viewport: opts.viewport } : {}) } });
  }
  /** The open tabs. An app's session may read them; driving the browser while in control goes through the live view page. */
  tabs() {
    return this.t.request<{ tabs: { tab: string; url: string; title: string }[] }>("POST", `${this.path}/actions`, { body: { action: "tabs" }, timeoutMs: 130_000 });
  }
}

/**
 * A computer's browser, driven from your code: the same actions Shoal's agent has. A stopped browser starts for an
 * action. Name an element by ref (from snapshot), text, or x and y.
 */
export class Browser extends BrowserView {
  start() {
    return this.t.request<{ state: string }>("POST", `${this.path}/start`, { body: {} });
  }
  stop() {
    return this.t.request<{ state: string }>("POST", `${this.path}/stop`, { body: {} });
  }
  /** One action, such as act("click", { text: "Sign in" }), answered as the browser gives it. */
  act<T = Record<string, unknown>>(action: string, fields: Record<string, unknown> = {}) {
    // Just above the longest wait an action may hold for on the computer (wait_for, ask_human).
    return this.t.request<T>("POST", `${this.path}/actions`, { body: { action, ...fields }, timeoutMs: 130_000 });
  }
  goto(url: string, fields: Record<string, unknown> = {}) {
    return this.act("navigate", { url, ...fields });
  }
  /** The page as text, each control with a ref to act on. */
  snapshot(fields: Record<string, unknown> = {}) {
    return this.act("snapshot", fields);
  }
  click(target: BrowserTarget) {
    return this.act("click", target);
  }
  type(value: string, target: BrowserTarget & { submit?: boolean }) {
    return this.act("type", { value, ...target });
  }
  readText(fields: BrowserTarget & { max_chars?: number } = {}) {
    return this.act("read_text", fields);
  }
  /** The page as an image's bytes. */
  async screenshot(opts: { full?: boolean; format?: "png" | "jpeg" } = {}): Promise<Uint8Array> {
    const r = await this.act<{ data?: string }>("screenshot", { full: opts.full ?? false, format: opts.format ?? "png" });
    const bin = atob(r.data ?? "");
    const out = new Uint8Array(bin.length);
    for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
    return out;
  }
}

/** A computer's remote MCP servers: list() them, each with its last check, or set() the whole list. */
export class McpServers {
  constructor(
    private readonly t: Transport,
    private readonly path: string,
  ) {
    Object.defineProperty(this, "t", { enumerable: false });
  }
  async list(): Promise<RemoteMCPServerStatus[]> {
    return (await this.t.request<{ servers: RemoteMCPServerStatus[] }>("GET", this.path)).servers;
  }
  /** Replace the whole list. Shoal checks each server before answering. */
  async set(servers: RemoteMCPServer[]): Promise<RemoteMCPServerStatus[]> {
    return (await this.t.request<{ servers: RemoteMCPServerStatus[] }>("PUT", this.path, { body: { servers } })).servers;
  }
}

class AgentList<T, R> {
  constructor(
    private readonly agent: Agent,
    private readonly sub: string,
    private readonly key: string,
  ) {}
  async list(): Promise<R[]> {
    return (await this.agent.transport.request<Record<string, R[]>>("GET", `${this.agent.path}/${this.sub}`))[this.key];
  }
  /** Replace the whole list. */
  async set(items: T[]): Promise<R[]> {
    return (
      await this.agent.transport.request<Record<string, R[]>>("PUT", `${this.agent.path}/${this.sub}`, {
        body: { [this.key]: items },
      })
    )[this.key];
  }
}

/**
 * The agent Shoal runs on a computer, with your organization's model key.
 *
 *   await pc.agent.configure({ provider: "openai", model: "gpt-5", wake_on: ["mail"] });
 *   const run = await pc.agent.run("Summarise today's mail");
 *   console.log((await run.wait()).answer);
 */
export class Agent {
  /** @internal */ readonly path: string;
  /** @internal */ readonly runsPath: string;
  /** @deprecated The computer's MCP servers: use pc.mcpServers, the same list. */
  readonly mcpServers: AgentList<RemoteMCPServer, RemoteMCPServerStatus>;
  /** Instructions the agent follows for a kind of task. The agent must be on to set them. */
  readonly skills: AgentList<Skill, Skill>;

  constructor(
    /** @internal */ readonly transport: Transport,
    computerPath: string,
  ) {
    Object.defineProperty(this, "transport", { enumerable: false });
    this.path = `${computerPath}/agent`;
    this.runsPath = `${computerPath}/runs`;
    this.mcpServers = new AgentList(this, "mcp", "servers");
    this.skills = new AgentList(this, "skills", "skills");
  }
  /** Whether the agent is on, its settings (null while off) and its MCP servers. */
  get() {
    return this.transport.request<AgentInfo>("GET", this.path);
  }
  /** Replace every setting and turn the agent on. */
  configure(settings: AgentSettings) {
    return this.transport.request<AgentInfo>("PUT", this.path, { body: settings });
  }
  /** Change only the settings given; the rest stay. Turns the agent on. */
  update(settings: Partial<AgentSettings>) {
    return this.transport.request<AgentInfo>("PATCH", this.path, { body: settings, retry: true });
  }
  /** Turn the agent off. Its runs stay readable. */
  turnOff() {
    return this.transport.request<void>("DELETE", this.path);
  }
  /** Start a run and return at once. Use `await run.wait()` for the answer. */
  /**
   * Start a run and return at once; `await run.wait()` for the answer. `files` are up to 10 paths on the computer
   * (upload them with pc.files first); images go to models that can see them.
   */
  async run(input = "", opts: { continueFrom?: string; files?: string[] } = {}) {
    const data = await this.transport.request<RunData>("POST", this.runsPath, {
      body: clean({ input, continue_from: opts.continueFrom, files: opts.files?.length ? opts.files : undefined }),
    });
    return new Run(this, data);
  }
  /** Start a run, wait for it and return the answer. Throws if it fails, times out or waits for an approval. */
  async ask(input: string, opts: { timeoutMs?: number } = {}) {
    const run = await (await this.run(input)).wait({ timeoutMs: opts.timeoutMs });
    if (run.state === "approval")
      throw new ShoalError(
        `Run ${run.id} is waiting for an approval: ${run.approvals.map((a) => a.tool ?? a.id).join(", ")}`,
        undefined,
        "approval",
      );
    if (run.state === "question")
      throw new ShoalError(`Run ${run.id} asked: ${run.questions[0]?.question ?? "a question"}`, undefined, "question");
    return run.answer ?? "";
  }
  /** The latest runs, newest first. */
  async runs(opts: { limit?: number } = {}) {
    const page = await this.transport.request<{ runs: RunData[] }>("GET", this.runsPath, { query: { limit: opts.limit } });
    return page.runs.map((d) => new Run(this, d));
  }
  async getRun(runId: string) {
    return new Run(this, await this.transport.request<RunData>("GET", `${this.runsPath}/${seg(runId)}`));
  }
}

export class Blueprints {
  constructor(private t: Transport) {}
  async list() {
    return (await this.t.request<{ data: Blueprint[] }>("GET", "/blueprints"))
      .data;
  }
  get(slug: string) {
    return this.t.request<Blueprint>("GET", `/blueprints/${seg(slug)}`);
  }
  /** Create or update a blueprint. A changed init script queues a new image build. */
  put(
    slug: string,
    fields: {
      init_script?: string;
      description?: string;
      tools?: string[];
      internet?: boolean;
      secret_names?: string[];
      note?: string;
    },
  ) {
    return this.t.request<Blueprint>("PUT", `/blueprints/${seg(slug)}`, {
      body: clean(fields),
    });
  }
}

export class Shoal {
  private t: Transport;
  /** Organization-wide secrets: every computer can use them. */
  readonly secrets: Secrets;
  readonly blueprints: Blueprints;

  constructor(opts: Options = {}) {
    const key = opts.apiKey ?? env("SHOAL_API_KEY");
    if (!key)
      throw new ShoalError(
        "Pass apiKey or set SHOAL_API_KEY. Create a key in the dashboard under Settings → API keys.",
      );
    const fetcher = opts.fetch ?? globalThis.fetch;
    if (!fetcher)
      throw new ShoalError("No fetch available. Pass one as the fetch option.");
    this.t = new Transport(
      key,
      opts.baseUrl ?? env("SHOAL_BASE_URL") ?? DEFAULT_BASE_URL,
      opts.timeout ?? 30_000,
      opts.maxRetries ?? 2,
      fetcher.bind(globalThis),
    );
    this.t.WebSocket = opts.WebSocket ?? (globalThis as { WebSocket?: WebSocketClass }).WebSocket;
    this.secrets = new Secrets(this.t, "/secrets");
    this.blueprints = new Blueprints(this.t);
  }

  /**
   * Events as they happen, over one WebSocket the SDK keeps open: a dropped connection is made again and picks
   * up after the last event received, so nothing is missed and nothing comes twice.
   *
   *     for await (const event of shoal.stream({ types: ["mail.received", "agent.*"] })) {
   *       console.log(event.type, event.agent_id, event.data);
   *     }
   */
  stream(opts: StreamOptions = {}) {
    return new EventStream(this.t, opts);
  }

  /**
   * A connect link for live events, good for one minute, to hand to an app or browser: they open it with
   * streamFromLinks (or @useshoal/react-native) and never see your key. The agent and types are signed into the
   * link, so it can never receive more.
   */
  /**
   * A short-lived token for one computer, to hand to an app: it can use the computer's MCP server, drive its agent and open its live events, and nothing else in the organization.
   * ttlSecs is 60 to 86400 (default 3600); rotating the computer's MCP key ends every session.
   */
  computerSession(agentId: string, opts: { ttlSecs?: number } = {}) {
    return this.t.request<ComputerSession>("POST", `/computers/${encodeURIComponent(agentId)}/sessions`, {
      body: clean({ ttl_secs: opts.ttlSecs }),
    });
  }

  streamLink(opts: { agentId?: string; types?: string[]; after?: string } = {}) {
    return this.t.request<StreamLink>("POST", "/stream", {
      body: clean({ agent_id: opts.agentId, types: opts.types, after: opts.after }),
      retry: true,
    });
  }

  /**
   * The computer for this agent id. The first call creates it, with these options; every later call
   * returns the same computer unchanged. Use computer.update() to change it.
   */
  async computer(agentId: string, opts: ComputerOptions = {}) {
    return new Computer(
      this.t,
      await this.t.request<ComputerData>("POST", "/computers", {
        body: clean({ agent_id: agentId, ...opts }),
        retry: true,
      }),
    );
  }

  /** The computer for this agent id, without creating one. Throws NotFoundError. */
  async getComputer(agentId: string) {
    return new Computer(
      this.t,
      await this.t.request<ComputerData>("GET", `/computers/${seg(agentId)}`),
    );
  }

  /** Every computer, in agent id order. */
  async *computers(
    opts: { label?: string; pageSize?: number } = {},
  ): AsyncGenerator<Computer> {
    let after: string | undefined;
    do {
      const page = await this.t.request<{
        data: ComputerData[];
        next: string | null;
      }>("GET", "/computers", {
        query: { label: opts.label, limit: opts.pageSize ?? 100, after },
      });
      for (const d of page.data) yield new Computer(this.t, d);
      after = page.next ?? undefined;
    } while (after);
  }

  /** Events, newest first. Stops after `limit` events if given. */
  async *events(
    opts: {
      agent_id?: string;
      type?: string;
      limit?: number;
      pageSize?: number;
    } = {},
  ): AsyncGenerator<ShoalEvent> {
    let before: string | undefined;
    let seen = 0;
    do {
      const page = await this.t.request<{
        data: ShoalEvent[];
        next: string | null;
      }>("GET", "/events", {
        query: {
          agent_id: opts.agent_id,
          type: opts.type,
          before,
          limit: opts.pageSize ?? 100,
        },
      });
      for (const e of page.data) {
        yield e;
        if (opts.limit !== undefined && ++seen >= opts.limit) return;
      }
      before = page.next ?? undefined;
    } while (before);
  }

  /** A month's usage and cost (YYYY-MM; the current month by default). */
  usage(opts: { month?: string; by?: "day" | "computer" } = {}) {
    return this.t.request<Usage>("GET", "/usage", { query: opts });
  }

  async invoices() {
    return (await this.t.request<{ data: Invoice[] }>("GET", "/invoices")).data;
  }
}

/* ───────── Callbacks ───────── */

const hex = (b: ArrayBuffer) =>
  Array.from(new Uint8Array(b), (x) => x.toString(16).padStart(2, "0")).join(
    "",
  );

/**
 * Check a callback really came from Shoal, then parse it.
 *
 * `body` is the raw request body (before any JSON parsing), `signature` the Shoal-Signature header and
 * `secret` your callback signing secret (whsec_…) from Settings → Callback. Calls older than `toleranceSeconds`
 * are refused, so a captured call can't be replayed later. Throws SignatureError.
 */
export async function verifyCallback(
  body: string | Uint8Array,
  signature: string | null | undefined,
  secret: string,
  opts: { toleranceSeconds?: number } = {},
): Promise<ShoalEvent> {
  if (!signature) throw new SignatureError("No Shoal-Signature header");
  const parts = Object.fromEntries(
    signature.split(",").map((p) => p.split("=", 2) as [string, string]),
  );
  const t = parts.t;
  const v1 = parts.v1;
  if (!t || !v1 || !/^\d+$/.test(t))
    throw new SignatureError("Malformed Shoal-Signature header");
  const raw = typeof body === "string" ? new TextEncoder().encode(body) : body;
  const prefix = new TextEncoder().encode(`${t}.`);
  const signed = new Uint8Array(prefix.length + raw.length);
  signed.set(prefix);
  signed.set(raw, prefix.length);
  const key = await crypto.subtle.importKey(
    "raw",
    new TextEncoder().encode(secret),
    { name: "HMAC", hash: "SHA-256" },
    false,
    ["sign"],
  );
  const expected = hex(await crypto.subtle.sign("HMAC", key, signed));
  let diff = expected.length ^ v1.length;
  for (let i = 0; i < Math.min(expected.length, v1.length); i++)
    diff |= expected.charCodeAt(i) ^ v1.charCodeAt(i);
  if (diff !== 0)
    throw new SignatureError(
      "Signature doesn't match. Check you're using this organization's signing secret and the raw body.",
    );
  const tolerance = opts.toleranceSeconds ?? 300;
  if (tolerance && Math.abs(Date.now() - Number(t)) > tolerance * 1000)
    throw new SignatureError("Callback is too old");
  const d = JSON.parse(new TextDecoder().decode(raw));
  return {
    id: d.id,
    type: d.type,
    org: d.org,
    agent_id: d.agent_id ?? null,
    created_at: d.created_at,
    data: d.data ?? {},
  };
}

export default Shoal;

export type StreamLink = { url: string; expires_at: string };

/** A short-lived token for one computer, made by your backend with shoal.computerSession. */
export type ComputerSession = { token: string; expires_at: string; agent_id: string; mcp_url: string | null };

/** Asks your backend for a computer session (from shoal.computerSession there). */
export type SessionSource = () => Promise<ComputerSession>;

/** A transport whose bearer is a computer session, renewed from the backend before it runs out. */
class SessionTransport extends Transport {
  private expires = 0;
  private pending: Promise<void> | null = null;

  constructor(
    private getSession: SessionSource,
    base: string,
    timeout: number,
    fetcher: typeof fetch,
  ) {
    super("", base, timeout, 2, fetcher);
  }

  async renew(force = false) {
    if (!force && this.apiKey && Date.now() < this.expires - 60_000) return;
    this.pending ??= (async () => {
      try {
        const s = await this.getSession();
        this.apiKey = s.token;
        this.expires = Date.parse(s.expires_at) || Date.now() + 300_000;
      } finally {
        this.pending = null;
      }
    })();
    await this.pending;
  }

  override async *sse(path: string, after: number, signal?: AbortSignal): AsyncGenerator<{ event: string; data: string }> {
    await this.renew();
    let first = true;
    try {
      for await (const f of super.sse(path, after, signal)) {
        first = false;
        yield f;
      }
    } catch (e) {
      // A session ends early when the computer's key is rotated: get a new one and try once more.
      if (!first || !(e instanceof AuthenticationError)) throw e;
      await this.renew(true);
      yield* super.sse(path, after, signal);
    }
  }

  override async request<T>(method: string, path: string, opts: Parameters<Transport["request"]>[2] = {}): Promise<T> {
    await this.renew();
    try {
      return await super.request<T>(method, path, opts);
    } catch (e) {
      // A session ends early when the computer's key is rotated: get a new one and try once more.
      if (!(e instanceof AuthenticationError)) throw e;
      await this.renew(true);
      return super.request<T>(method, path, opts);
    }
  }
}

/**
 * Shoal's agent on one computer, in an app or browser, with a session your backend makes, so no API key ships in
 * the app. The agent runs on Shoal; the app follows it and answers it:
 *
 *  - agent: start runs, follow them, send messages, answer its questions and approvals.
 *  - stream(): what the person should see, live (APP_EVENTS).
 *
 * A session doesn't open the computer's MCP server: that is for an agent loop of your own, on your server.
 *
 *     const pc = connectComputer("agent-0042", () => fetch("/my-backend/shoal-session").then((r) => r.json()));
 *     const run = await pc.agent.run("Summarise today's mail");
 */
export class AppComputer {
  readonly agent: Agent;
  /** Upload a file under uploads/ for the agent, such as a photo the person took. A session can't download. */
  /** See the browser and hand a person its live view; actions stay with your backend. */
  readonly browser: BrowserView;
  readonly files: Files;
  private t: SessionTransport;

  constructor(
    readonly agentId: string,
    getSession: SessionSource,
    opts: { baseUrl?: string; fetch?: typeof fetch; WebSocket?: WebSocketClass; timeout?: number } = {},
  ) {
    const fetcher = opts.fetch ?? globalThis.fetch;
    if (!fetcher) throw new ShoalError("No fetch available. Pass one as the fetch option.");
    this.t = new SessionTransport(getSession, opts.baseUrl ?? env("SHOAL_BASE_URL") ?? DEFAULT_BASE_URL, opts.timeout ?? 30_000, fetcher.bind(globalThis));
    this.t.WebSocket = opts.WebSocket ?? (globalThis as { WebSocket?: WebSocketClass }).WebSocket;
    this.agent = new Agent(this.t, `/computers/${encodeURIComponent(agentId)}`);
    this.files = new Files(this.t, `/computers/${encodeURIComponent(agentId)}/files`);
    this.browser = new BrowserView(this.t, `/computers/${encodeURIComponent(agentId)}/browser`);
  }

  /** The computer's fields (without its long-lived keys). */
  get() {
    return this.t.request<ComputerData>("GET", `/computers/${encodeURIComponent(this.agentId)}`);
  }

  /** What the person should see on this computer, live, over a WebSocket kept open and reconnected. */
  stream(opts: Omit<StreamOptions, "agentId"> = {}) {
    return new EventStream(this.t, { types: [...APP_EVENTS], ...opts, agentId: this.agentId });
  }
}

/** Shorthand for new AppComputer(agentId, getSession, opts). */
export function connectComputer(agentId: string, getSession: SessionSource, opts: ConstructorParameters<typeof AppComputer>[2] = {}) {
  return new AppComputer(agentId, getSession, opts);
}

/** Asks your backend for a fresh connect link (from shoal.streamLink there), passing on where to pick up. */
export type LinkSource = (p: { after?: string }) => Promise<string | StreamLink>;

/**
 * Live events in an app or browser, from links your backend makes, so no key ships in the app. The stream asks
 * getLink for a new link each time it connects, with the last event id to pick up after.
 *
 *     const events = streamFromLinks(async ({ after }) =>
 *       (await fetch("/my-backend/shoal-link?after=" + (after ?? ""))).json());
 *     for await (const e of events) show(e);
 */
export function streamFromLinks(getLink: LinkSource, opts: Omit<StreamOptions, "agentId" | "types"> & { WebSocket?: WebSocketClass } = {}) {
  const t = { WebSocket: opts.WebSocket ?? (globalThis as { WebSocket?: WebSocketClass }).WebSocket } as Transport;
  return new EventStream(t, opts, getLink);
}

export type StreamOptions = {
  /** Only this agent's computer. */
  agentId?: string;
  /** Event types ("mail.received") or families ("agent.*"). */
  types?: string[];
  /** Start after this event id: a stream that picks up where an earlier one stopped. */
  after?: string;
  /** Called each time the connection is made, the first time and after a reconnect. */
  onConnect?: () => void;
};

const PING_EVERY_MS = 30_000; // the server answers the text "ping" with "pong"
const IDLE_LIMIT_MS = 75_000; // no message for this long: the connection is gone, make a new one
const SEEN_MAX = 1000; // a reconnect replays from the last event, so a few can come twice

/** The organization's events over a WebSocket the SDK keeps open. Iterate it with for await; close() ends it. */
export class EventStream implements AsyncIterable<ShoalEvent> {
  lastEventId: string | undefined;
  private ws: InstanceType<WebSocketClass> | null = null;
  private queue: ShoalEvent[] = [];
  private waiting: ((r: IteratorResult<ShoalEvent>) => void) | null = null;
  private failure: ((e: unknown) => void) | null = null;
  private error: unknown = null;
  private seen = new Set<string>();
  private order: string[] = [];
  private closed = false;
  private backoff = 500;
  private timers: ReturnType<typeof setTimeout>[] = [];
  private lastMessage = 0;
  private agentId?: string;
  private types?: string[];
  private started = false;

  constructor(
    private t: Transport,
    private opts: StreamOptions,
    private getLink?: LinkSource,
  ) {
    this.agentId = opts.agentId;
    this.types = opts.types;
    this.lastEventId = opts.after;
  }

  [Symbol.asyncIterator](): AsyncIterator<ShoalEvent> {
    if (!this.started) {
      this.started = true;
      void this.connect();
    }
    return {
      next: () => {
        if (this.queue.length) return Promise.resolve({ value: this.queue.shift()!, done: false });
        if (this.error) return Promise.reject(this.error);
        if (this.closed) return Promise.resolve({ value: undefined, done: true });
        return new Promise((resolve, reject) => {
          this.waiting = resolve;
          this.failure = reject;
        });
      },
      return: async () => {
        this.close();
        return { value: undefined, done: true };
      },
    };
  }

  /** Changes what this stream receives, now and after any reconnect. */
  setFilter(f: { agentId?: string; types?: string[] }) {
    this.agentId = f.agentId;
    this.types = f.types;
    try {
      this.ws?.send(JSON.stringify({ op: "filter", agent_id: f.agentId ?? null, types: f.types ?? null }));
    } catch {
      // the reconnect sends the new filter
    }
  }

  close() {
    this.closed = true;
    this.drop();
    if (this.waiting) this.waiting({ value: undefined, done: true });
    this.waiting = this.failure = null;
  }

  private push(e: ShoalEvent) {
    if (this.waiting) {
      const w = this.waiting;
      this.waiting = this.failure = null;
      w({ value: e, done: false });
    } else this.queue.push(e);
  }

  private fail(e: unknown) {
    this.error = e;
    this.closed = true;
    this.drop();
    if (this.failure) this.failure(e);
    this.waiting = this.failure = null;
  }

  private async connect() {
    if (this.closed) return;
    const WS = this.t.WebSocket;
    if (!WS) return this.fail(new ShoalError("No WebSocket available: on Node 18 or 20, pass the ws package's as the WebSocket option."));
    let link: { url: string };
    try {
      if (this.getLink) {
        const got = await this.getLink({ after: this.lastEventId });
        link = typeof got === "string" ? { url: got } : got;
        // A link from a backend may not carry where to pick up: add it (the server checks it against the link's scope).
        if (this.lastEventId && !/[?&]after=/.test(link.url)) link = { url: `${link.url}&after=${encodeURIComponent(this.lastEventId)}` };
      } else {
        link = await this.t.request("POST", "/stream", {
          body: clean({ agent_id: this.agentId, types: this.types, after: this.lastEventId }),
          retry: true,
        });
      }
    } catch (e) {
      // A bad key or filter doesn't get better by trying again.
      if (e instanceof AuthenticationError || e instanceof InvalidRequestError || e instanceof NotFoundError) return this.fail(e);
      return this.retry();
    }
    if (this.closed) return;
    const ws = new WS(link.url);
    this.ws = ws;
    this.lastMessage = Date.now();
    ws.onmessage = (m) => {
      this.lastMessage = Date.now();
      const text = typeof m.data === "string" ? m.data : String(m.data);
      if (text === "pong") return;
      let msg: { op?: string; event?: ShoalEvent };
      try {
        msg = JSON.parse(text);
      } catch {
        return;
      }
      if (msg.op === "hello") {
        this.backoff = 500;
        this.opts.onConnect?.();
      } else if (msg.op === "event" && msg.event?.id && !this.seen.has(msg.event.id)) {
        this.seen.add(msg.event.id);
        this.order.push(msg.event.id);
        if (this.order.length > SEEN_MAX) this.seen.delete(this.order.shift()!);
        this.lastEventId = msg.event.id;
        this.push(msg.event);
      }
    };
    ws.onclose = () => {
      if (this.ws !== ws) return;
      this.drop();
      this.retry();
    };
    ws.onerror = () => {
      try {
        ws.close();
      } catch {
        // already closed
      }
    };
    const tick = setInterval(() => {
      if (Date.now() - this.lastMessage > IDLE_LIMIT_MS) {
        try {
          ws.close();
        } catch {
          // already closed
        }
        if (this.ws === ws) {
          this.drop();
          this.retry();
        }
        return;
      }
      try {
        if (ws.readyState === 1) ws.send("ping");
      } catch {
        // the close handler reconnects
      }
    }, PING_EVERY_MS);
    // A pinging timer shouldn't keep a Node process alive on its own.
    (tick as { unref?: () => void }).unref?.();
    this.timers.push(tick as unknown as ReturnType<typeof setTimeout>);
  }

  private retry() {
    if (this.closed) return;
    const wait = this.backoff * (0.5 + Math.random() / 2);
    this.backoff = Math.min(this.backoff * 2, 30_000);
    this.timers.push(setTimeout(() => void this.connect(), wait));
  }

  private drop() {
    for (const t of this.timers) clearTimeout(t), clearInterval(t);
    this.timers = [];
    const ws = this.ws;
    this.ws = null;
    if (ws) {
      ws.onclose = ws.onmessage = ws.onerror = null;
      try {
        ws.close();
      } catch {
        // already closed
      }
    }
  }
}
