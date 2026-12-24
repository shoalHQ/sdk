package shoal

import (
	"context"
	"fmt"
	"net/url"
	"strconv"
	"time"
)

// Skill is instructions the agent follows for a kind of task.
type Skill struct {
	Name        string `json:"name"`                  // a–z, 0–9 and -
	Description string `json:"description,omitempty"` // when to use it; the agent picks a skill by this line
	Content     string `json:"content"`
	Enabled     *bool  `json:"enabled,omitempty"` // default true
	Always      bool   `json:"always,omitempty"`  // true: in every run; false: read when a task needs it
}

// RemoteMCPServer is a remote MCP server the agent and its scripts can call.
type RemoteMCPServer struct {
	Name    string            `json:"name"`              // what the agent sees its tools under: a–z, 0–9 and _
	URL     string            `json:"url"`               // https, Streamable HTTP
	Headers map[string]string `json:"headers,omitempty"` // values may use {{secret:NAME}}
	Tools   []string          `json:"tools,omitempty"`   // only these tools; empty means all

	// Read back only.
	Status     string   `json:"status,omitempty"` // Ready, Unchecked, Unreachable, Unauthorized or Incompatible
	Detail     string   `json:"detail,omitempty"`
	ToolsFound []string `json:"tools_found,omitempty"`
}

// Schedule runs the agent at a cron time (UTC) with an input.
type Schedule struct {
	Name  string `json:"name"`
	Cron  string `json:"cron"`
	Input string `json:"input"`
}

// HelperType is a kind of smaller agent the agent can hand parts of a task to.
type HelperType struct {
	Name         string `json:"name"`
	Description  string `json:"description"`
	Instructions string `json:"instructions"`
	MaxSteps     int    `json:"max_steps,omitempty"`
}

// Helpers are smaller agents the agent can hand parts of a task to.
type Helpers struct {
	Enabled    bool         `json:"enabled"`
	MaxLive    int          `json:"max_live,omitempty"`
	Background bool         `json:"background,omitempty"`
	Model      string       `json:"model,omitempty"`
	Types      []HelperType `json:"types,omitempty"`
}

// Limits for each run. Zero leaves Shoal's default.
type Limits struct {
	ModelCalls   int `json:"model_calls,omitempty"`
	WorkSecs     int `json:"work_secs,omitempty"`
	InputTokens  int `json:"input_tokens,omitempty"`
	OutputTokens int `json:"output_tokens,omitempty"`
}

// AgentSettings are the agent's settings. Provider and Model are required; the organization needs a model key for
// the provider.
type AgentSettings struct {
	Provider            string     `json:"provider"`
	Model               string     `json:"model"`
	Instructions        string     `json:"instructions,omitempty"`
	Effort              string     `json:"effort,omitempty"` // low, medium or high
	Limits              *Limits    `json:"limits,omitempty"`
	WakeOn              []string   `json:"wake_on,omitempty"` // "mail", "request"
	Schedules           []Schedule `json:"schedules,omitempty"`
	AskBefore           []string   `json:"ask_before,omitempty"` // actions a person approves first, such as "browser"
	ApprovalTimeoutSecs int        `json:"approval_timeout_secs,omitempty"`
	Helpers             *Helpers   `json:"helpers,omitempty"`
	Skills              []Skill    `json:"skills,omitempty"`
}

// AgentInfo is whether the agent is on, its settings (nil while off) and its MCP servers.
type AgentInfo struct {
	Enabled    bool              `json:"enabled"`
	Settings   *AgentSettings    `json:"settings"`
	MCPServers []RemoteMCPServer `json:"mcp_servers"`
}

// Agent is the agent Shoal runs on a computer, with your organization's model key.
type Agent struct {
	c    *Client
	path string
	runs string
}

// Get returns whether the agent is on, its settings and its MCP servers.
func (a *Agent) Get(ctx context.Context) (*AgentInfo, error) {
	var out AgentInfo
	return &out, a.c.do(ctx, request{method: "GET", path: a.path}, &out)
}

// Configure replaces every setting and turns the agent on.
func (a *Agent) Configure(ctx context.Context, s AgentSettings) (*AgentInfo, error) {
	var out AgentInfo
	return &out, a.c.do(ctx, request{method: "PUT", path: a.path, body: s}, &out)
}

// Update changes only the settings given (keys as in the API, such as "effort") and turns the agent on.
func (a *Agent) Update(ctx context.Context, changes map[string]any) (*AgentInfo, error) {
	var out AgentInfo
	return &out, a.c.do(ctx, request{method: "PATCH", path: a.path, body: changes, retry: yes()}, &out)
}

// TurnOff turns the agent off. Its runs stay readable.
func (a *Agent) TurnOff(ctx context.Context) error {
	return a.c.do(ctx, request{method: "DELETE", path: a.path}, nil)
}

// MCPServers returns the computer's remote MCP servers.
//
// Deprecated: use Computer.MCPServers, the same list.
func (a *Agent) MCPServers(ctx context.Context) ([]RemoteMCPServer, error) {
	var out struct {
		Servers []RemoteMCPServer `json:"servers"`
	}
	return out.Servers, a.c.do(ctx, request{method: "GET", path: a.path + "/mcp"}, &out)
}

// SetMCPServers replaces the computer's remote MCP servers.
//
// Deprecated: use Computer.SetMCPServers, the same list.
func (a *Agent) SetMCPServers(ctx context.Context, servers []RemoteMCPServer) ([]RemoteMCPServer, error) {
	if servers == nil {
		servers = []RemoteMCPServer{}
	}
	var out struct {
		Servers []RemoteMCPServer `json:"servers"`
	}
	return out.Servers, a.c.do(ctx, request{method: "PUT", path: a.path + "/mcp", body: map[string]any{"servers": servers}}, &out)
}

// Skills returns the agent's skills.
func (a *Agent) Skills(ctx context.Context) ([]Skill, error) {
	var out struct {
		Skills []Skill `json:"skills"`
	}
	return out.Skills, a.c.do(ctx, request{method: "GET", path: a.path + "/skills"}, &out)
}

// SetSkills replaces the skills. The agent must be on.
func (a *Agent) SetSkills(ctx context.Context, skills []Skill) ([]Skill, error) {
	if skills == nil {
		skills = []Skill{}
	}
	var out struct {
		Skills []Skill `json:"skills"`
	}
	return out.Skills, a.c.do(ctx, request{method: "PUT", path: a.path + "/skills", body: map[string]any{"skills": skills}}, &out)
}

// Approval is a step the agent is waiting on a person to approve.
type Approval struct {
	ID        string  `json:"id"`
	Tool      *string `json:"tool"`
	Action    *string `json:"action"`
	Args      any     `json:"args"`
	ExpiresAt *string `json:"expires_at"`
}

// Question is a question the agent asked the person and waits on. Answer it with Run.Reply.
type Question struct {
	ID        string   `json:"id"`
	Question  string   `json:"question"`
	Choices   []string `json:"choices"`
	ExpiresAt *string  `json:"expires_at"`
}

// AppEvents are the events meant for a person, as an app shows them. A stream link for an app carries only these.
var AppEvents = []string{"agent.said", "agent.question", "agent.needs_approval", "agent.answered", "agent.failed", "agent.sent"}

// Run is one run of the agent.
type Run struct {
	ID            string           `json:"id"`
	State         string           `json:"state"` // queued, running, approval, question, waiting (answered), failed or cancelled
	Answer        *string          `json:"answer"`
	Error         *string          `json:"error"`
	Origin        *string          `json:"origin"`
	ContinuedFrom *string          `json:"continued_from"`
	CreatedAt     *string          `json:"created_at"`
	UpdatedAt     *string          `json:"updated_at"`
	Usage         map[string]int64 `json:"usage"`
	Approvals     []Approval       `json:"approvals"`
	Questions     []Question       `json:"questions"`
	Helpers       []map[string]any `json:"helpers"`

	a *Agent
}

// RunEvent is one step of a run: input, assistant text, a tool call or result, an approval or a state change.
type RunEvent = map[string]any

// Finished reports whether the run has stopped. "waiting" means it answered and can be continued.
func (r *Run) Finished() bool {
	switch r.State {
	case "waiting", "done", "failed", "cancelled":
		return true
	}
	return false
}

// Text returns the answer, or "" when there is none.
func (r *Run) Text() string {
	if r.Answer == nil {
		return ""
	}
	return *r.Answer
}

func (r *Run) path() string { return r.a.runs + "/" + seg(r.ID) }

// Run starts a run and returns at once. Use Run.Wait for the answer. continueFrom carries on from an earlier run.
func (a *Agent) Run(ctx context.Context, input, continueFrom string) (*Run, error) {
	return a.RunWith(ctx, RunInput{Input: input, ContinueFrom: continueFrom})
}

// RunInput is what RunWith starts a run with.
type RunInput struct {
	Input string
	// Files are up to 10 paths on the computer (upload them with Computer.Files first). Images go to models that
	// can see them.
	Files        []string
	ContinueFrom string
}

// RunWith starts a run with files, and returns at once.
func (a *Agent) RunWith(ctx context.Context, in RunInput) (*Run, error) {
	body := map[string]any{"input": in.Input}
	if len(in.Files) > 0 {
		body["files"] = in.Files
	}
	if in.ContinueFrom != "" {
		body["continue_from"] = in.ContinueFrom
	}
	r := &Run{a: a}
	return r, a.c.do(ctx, request{method: "POST", path: a.runs, body: body}, r)
}

// Ask starts a run, waits for it and returns the answer. It fails if the run fails or stops for an approval.
func (a *Agent) Ask(ctx context.Context, input string) (string, error) {
	r, err := a.Run(ctx, input, "")
	if err != nil {
		return "", err
	}
	if err := r.Wait(ctx, 2*time.Second); err != nil {
		return "", err
	}
	if r.State == "approval" {
		return "", &Error{Status: 409, Code: "approval", Message: fmt.Sprintf("run %s is waiting for an approval", r.ID)}
	}
	if r.State == "question" {
		return "", &Error{Status: 409, Code: "question", Message: fmt.Sprintf("run %s asked a question and waits for the answer", r.ID)}
	}
	return r.Text(), nil
}

// Runs returns the latest runs, newest first.
func (a *Agent) Runs(ctx context.Context, limit int) ([]*Run, error) {
	q := url.Values{}
	if limit > 0 {
		q.Set("limit", strconv.Itoa(limit))
	}
	var out struct {
		Runs []*Run `json:"runs"`
	}
	if err := a.c.do(ctx, request{method: "GET", path: a.runs, query: q}, &out); err != nil {
		return nil, err
	}
	for _, r := range out.Runs {
		r.a = a
	}
	return out.Runs, nil
}

// GetRun returns one run.
func (a *Agent) GetRun(ctx context.Context, id string) (*Run, error) {
	r := &Run{a: a}
	return r, a.c.do(ctx, request{method: "GET", path: a.runs + "/" + seg(id)}, r)
}

// Refresh reloads the run.
func (r *Run) Refresh(ctx context.Context) error {
	return r.a.c.do(ctx, request{method: "GET", path: r.path()}, r)
}

// RunFailedError is returned by Wait when the run failed or was cancelled.
type RunFailedError struct{ Run *Run }

func (e *RunFailedError) Error() string {
	why := "no reason given"
	if e.Run.Error != nil {
		why = *e.Run.Error
	}
	return fmt.Sprintf("shoal: run %s %s: %s", e.Run.ID, e.Run.State, why)
}

// Wait polls until the run stops, or stops for a person: an approval (State "approval") or a question (State
// "question"). Bound it with ctx. It returns a
// *RunFailedError if the run failed or was cancelled.
func (r *Run) Wait(ctx context.Context, poll time.Duration) error {
	if poll <= 0 {
		poll = 2 * time.Second
	}
	for !r.Finished() && r.State != "approval" && r.State != "question" {
		if err := sleepCtx(ctx, poll); err != nil {
			return err
		}
		if err := r.Refresh(ctx); err != nil {
			return err
		}
	}
	if r.State == "failed" || r.State == "cancelled" {
		return &RunFailedError{Run: r}
	}
	return nil
}

// Events returns the run's steps after the cursor, waiting up to wait seconds (at most 25) for new ones, and the
// cursor to pass next time.
func (r *Run) Events(ctx context.Context, after int, wait int) ([]RunEvent, int, error) {
	q := url.Values{"after": {strconv.Itoa(after)}, "wait": {strconv.Itoa(wait)}}
	var out struct {
		Events []RunEvent `json:"events"`
		Next   int        `json:"next"`
	}
	if err := r.a.c.do(ctx, request{method: "GET", path: r.path() + "/events", query: q}, &out); err != nil {
		return nil, after, err
	}
	return out.Events, out.Next, nil
}

// Follow calls fn for each step, oldest first, until the run stops or fn returns an error.
func (r *Run) Follow(ctx context.Context, fn func(RunEvent) error) error {
	after := 0
	for {
		events, next, err := r.Events(ctx, after, 20)
		if err != nil {
			return err
		}
		for _, e := range events {
			if err := fn(e); err != nil {
				return err
			}
		}
		after = next
		if len(events) == 0 {
			if err := r.Refresh(ctx); err != nil {
				return err
			}
			if r.Finished() {
				return nil
			}
		}
	}
}

// Message is one entry of a run shown as a conversation: what a person should see. From is "person", "agent" or
// "shoal"; Type is "message", "question", "approval" or "status"; Text is always set. Notes to the agent, its helpers
// and its tool calls are left out.
type Message struct {
	ID       string           `json:"id"`
	Run      string           `json:"run"`
	Seq      int              `json:"seq"`
	At       *string          `json:"at"`
	From     string           `json:"from"`
	Type     string           `json:"type"`
	Text     string           `json:"text"`
	Question *MessageQuestion `json:"question,omitempty"`
	Approval *MessageApproval `json:"approval,omitempty"`
	// Files is set on a person's message: the paths of the files it handed the agent.
	Files []string `json:"files,omitempty"`
}

// MessageQuestion is a question the agent asked and how it ended: State is "waiting", "answered" or "expired".
type MessageQuestion struct {
	ID      string   `json:"id"`
	Choices []string `json:"choices"`
	State   string   `json:"state"`
	Answer  *string  `json:"answer"`
}

// MessageApproval is a step the agent asked to take: State is "waiting", "approved", "denied" or "expired".
type MessageApproval struct {
	ID     string  `json:"id"`
	Tool   *string `json:"tool"`
	Action *string `json:"action"`
	State  string  `json:"state"`
}

// Conversation is a run and the runs it carries on from, oldest first. More is true when earlier runs were left out.
type Conversation struct {
	Runs     []Run     `json:"runs"`
	Messages []Message `json:"messages"`
	More     bool      `json:"more"`
}

// Messages returns this run as a conversation, oldest first.
func (r *Run) Messages(ctx context.Context) ([]Message, error) {
	var out struct {
		Messages []Message `json:"messages"`
	}
	err := r.a.c.do(ctx, request{method: "GET", path: r.path() + "/messages"}, &out)
	return out.Messages, err
}

// Conversation returns this run and the runs it carries on from (continued_from), oldest first, as one conversation.
func (r *Run) Conversation(ctx context.Context) (*Conversation, error) {
	var out Conversation
	return &out, r.a.c.do(ctx, request{method: "GET", path: r.path() + "/conversation"}, &out)
}

// Message sends the running agent a message; it reads it at its next step.
func (r *Run) Message(ctx context.Context, text string) error {
	return r.MessageWith(ctx, text, nil)
}

// MessageWith sends the running agent a message with files on the computer.
func (r *Run) MessageWith(ctx context.Context, text string, files []string) error {
	body := map[string]any{"input": text}
	if len(files) > 0 {
		body["files"] = files
	}
	return r.a.c.do(ctx, request{method: "POST", path: r.path() + "/messages", body: body}, r)
}

// Cancel stops the run.
func (r *Run) Cancel(ctx context.Context) error {
	return r.a.c.do(ctx, request{method: "POST", path: r.path() + "/cancel"}, r)
}

// Reply answers a question the agent asked (agent.question): by its id, or the only one waiting when id is "".
// When it gave choices, the answer must be one of them. The run carries on from where it waited.
func (r *Run) Reply(ctx context.Context, id, answer string) error {
	if id == "" {
		if len(r.Questions) != 1 {
			return &Error{Code: "question", Message: fmt.Sprintf("run %s has %d questions waiting; pass the id of one", r.ID, len(r.Questions))}
		}
		id = r.Questions[0].ID
	}
	return r.a.c.do(ctx, request{method: "POST", path: r.path() + "/questions/" + seg(id), body: map[string]string{"answer": answer}}, r)
}

// Approve approves a waiting step: by id, or the only one waiting when id is "".
func (r *Run) Approve(ctx context.Context, id, reason string) error {
	return r.decide(ctx, "approve", id, reason)
}

// Deny denies a waiting step: by id, or the only one waiting when id is "".
func (r *Run) Deny(ctx context.Context, id, reason string) error {
	return r.decide(ctx, "deny", id, reason)
}

func (r *Run) decide(ctx context.Context, decision, id, reason string) error {
	if id == "" {
		if len(r.Approvals) != 1 {
			return &Error{Code: "approval", Message: fmt.Sprintf("run %s has %d approvals waiting; pass the id of one", r.ID, len(r.Approvals))}
		}
		id = r.Approvals[0].ID
	}
	body := map[string]string{"decision": decision}
	if reason != "" {
		body["reason"] = reason
	}
	return r.a.c.do(ctx, request{method: "POST", path: r.path() + "/approvals/" + seg(id), body: body}, r)
}

// FollowUp starts a new run that carries on from this one's conversation.
func (r *Run) FollowUp(ctx context.Context, text string) (*Run, error) {
	return r.a.Run(ctx, text, r.ID)
}

// FollowUpWith starts a new run that carries on from this one, with files on the computer.
func (r *Run) FollowUpWith(ctx context.Context, text string, files []string) (*Run, error) {
	return r.a.RunWith(ctx, RunInput{Input: text, Files: files, ContinueFrom: r.ID})
}
