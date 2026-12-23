/**
 * Shoal: give each of your agents its own computer.
 *
 *   const shoal = new Shoal(); // reads SHOAL_API_KEY
 *   const pc = await shoal.computer("agent-0042", { blueprint: "bookkeeper" });
 *
 * No dependencies; works wherever fetch and Web Crypto exist (Node 18+, Bun, Deno, Workers).
 */

export const VERSION = "0.2.0";
const DEFAULT_BASE_URL = "https://dev.useshoal.com/api/v1";

export type Size = "512mb" | "1gb" | "2gb" | "4gb";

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
  constructor(
    readonly apiKey: string,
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
              : {}),
          },
          body: opts.body !== undefined ? JSON.stringify(opts.body) : undefined,
          signal: AbortSignal.timeout(this.timeout),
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
      const text = await res.text();
      let body: unknown = text;
      try {
        body = JSON.parse(text);
      } catch {}
      if (res.status >= 400) throw errorFor(res.status, body);
      return body as T;
    }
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
  size: Size;
  labels: string[];
  internet: boolean;
  stop_when_idle: boolean;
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
  size: Size;
  internet: boolean;
  stop_when_idle: boolean;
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
  org?: string;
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
  size?: Size;
  labels?: string[];
  internet?: boolean;
  stop_when_idle?: boolean;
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
  size!: Size;
  labels!: string[];
  internet!: boolean;
  stop_when_idle!: boolean;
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
  /** The agent Shoal runs on this computer: its settings, MCP servers, skills and runs. */
  readonly agent: Agent;

  constructor(
    private readonly t: Transport,
    data: ComputerData,
  ) {
    Object.defineProperty(this, "t", { enumerable: false });
    this.load(data);
    this.secrets = new Secrets(t, `${this.path}/secrets`);
    this.agent = new Agent(t, this.path);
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
  /** Change settings. The size can only change while the computer is stopped. */
  async update(changes: {
    size?: Size;
    internet?: boolean;
    stop_when_idle?: boolean;
    metadata?: Record<string, unknown>;
  }) {
    return this.load(
      await this.t.request<ComputerData>("PATCH", this.path, {
        body: clean(changes),
        retry: true,
      }),
    );
  }
  /** Move a stopped computer to its blueprint's newest image. Files and data stay. */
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
export type RunState = "queued" | "running" | "approval" | "waiting" | "failed" | "cancelled" | (string & {});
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
  helpers: { id: string; type: string | null; task: string | null; state: string | null; result: string | null; error: string | null }[];
};
/** One step of a run: input, assistant text, a tool call or result, an approval or a state change. */
export type RunEvent = { seq: number; at: number; kind: string; text?: string; name?: string; args?: unknown; [k: string]: unknown };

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
  helpers: RunData["helpers"] = [];

  constructor(
    private readonly agent: Agent,
    data: Partial<RunData> & { id: string },
  ) {
    Object.defineProperty(this, "agent", { enumerable: false });
    this.load(data);
  }
  private load(d: Partial<RunData>) {
    Object.assign(this, { ...d, approvals: d.approvals ?? [], helpers: d.helpers ?? [], usage: d.usage ?? {} });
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
   * Wait until the run stops, or stops for an approval. Read `run.answer`.
   * Throws RunFailedError if it failed or was cancelled, RunTimeoutError after `timeoutMs`.
   */
  async wait(opts: { timeoutMs?: number; pollMs?: number; throwOnFailure?: boolean } = {}) {
    const { timeoutMs = 600_000, pollMs = 2000, throwOnFailure = true } = opts;
    const deadline = Date.now() + timeoutMs;
    while (!this.finished && this.state !== "approval") {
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
  /** Send the running agent a message; it reads it at its next step. */
  async message(text: string) {
    return this.load(await this.t.request<RunData>("POST", `${this.path}/messages`, { body: { input: text } }));
  }
  async cancel() {
    return this.load(await this.t.request<RunData>("POST", `${this.path}/cancel`));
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
  followUp(text: string) {
    return this.agent.run(text, { continueFrom: this.id });
  }
  toJSON(): RunData {
    return { ...(this as unknown as RunData) };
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
  /** Remote MCP servers the agent and its scripts can call. Header values may use {{secret:NAME}}. */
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
  async run(input: string, opts: { continueFrom?: string } = {}) {
    const data = await this.transport.request<RunData>("POST", this.runsPath, {
      body: clean({ input, continue_from: opts.continueFrom }),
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
      size?: Size;
      internet?: boolean;
      stop_when_idle?: boolean;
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
    this.secrets = new Secrets(this.t, "/secrets");
    this.blueprints = new Blueprints(this.t);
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
