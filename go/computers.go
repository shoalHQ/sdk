package shoal

import (
	"context"
	"net/url"
	"strconv"
)

// Computer is one agent's computer. Get it with Client.Computer.
type Computer struct {
	ID               string            `json:"id"`
	AgentID          string            `json:"agent_id"`
	Status           string            `json:"status"` // "working" when a tool ran in the last two minutes, else "idle"
	LastActiveAt     *string           `json:"last_active_at"`
	Blueprint        string            `json:"blueprint"`
	ImageVersion     *int              `json:"image_version"`
	UpgradeAvailable bool              `json:"upgrade_available"`
	Labels           []string          `json:"labels"`
	Internet         bool              `json:"internet"`
	MailAllow        []string          `json:"mail_allow"`
	StorageBytes     int64             `json:"storage_bytes"`
	Metadata         map[string]any    `json:"metadata"`
	MCPURL           *string           `json:"mcp_url"`
	MCPKey           *string           `json:"mcp_key"` // opens this computer's MCP server and no other
	RAPURL           *string           `json:"rap_url"`
	CallbackURL      *string           `json:"callback_url"`
	Addresses        map[string]string `json:"addresses,omitempty"`
	CreatedAt        *string           `json:"created_at"`
	LastRunAt        *string           `json:"last_run_at"`

	c *Client
}

func (pc *Computer) path() string { return "/computers/" + seg(pc.AgentID) }

// Secrets of this computer. Organization-wide ones show up in List too.
func (pc *Computer) Secrets() *Secrets { return &Secrets{c: pc.c, base: pc.path() + "/secrets"} }

// Agent is the agent Shoal runs on this computer: its settings, MCP servers, skills and runs.
// MCPServers returns this computer's remote MCP servers, each with its last check. Code mode reaches them with
// mcp.tools() and mcp.call(), whichever agent is connected, and Shoal's agent calls them too.
func (pc *Computer) MCPServers(ctx context.Context) ([]RemoteMCPServer, error) {
	var out struct {
		Servers []RemoteMCPServer `json:"servers"`
	}
	return out.Servers, pc.c.do(ctx, request{method: "GET", path: pc.path() + "/mcp-servers"}, &out)
}

// SetMCPServers replaces this computer's remote MCP servers. Header values may use {{secret:NAME}}. Shoal checks each
// before answering.
func (pc *Computer) SetMCPServers(ctx context.Context, servers []RemoteMCPServer) ([]RemoteMCPServer, error) {
	if servers == nil {
		servers = []RemoteMCPServer{}
	}
	var out struct {
		Servers []RemoteMCPServer `json:"servers"`
	}
	return out.Servers, pc.c.do(ctx, request{method: "PUT", path: pc.path() + "/mcp-servers", body: map[string]any{"servers": servers}}, &out)
}

// Files is a computer's files: upload bytes, download them. Upload an image, then hand it to the agent with
// Agent.RunWith(ctx, RunInput{Files: ...}).
func (pc *Computer) Files() *Files { return &Files{c: pc.c, path: pc.path() + "/files"} }

// Files uploads and downloads a computer's files.
type Files struct {
	c    *Client
	path string
}

// FileInfo is what an upload answers.
type FileInfo struct {
	Path string `json:"path"`
	Size int64  `json:"size"`
}

// Upload writes data to path on the computer, making folders as needed; up to 25 MB.
func (f *Files) Upload(ctx context.Context, path string, data []byte) (*FileInfo, error) {
	if data == nil {
		data = []byte{}
	}
	out := &FileInfo{}
	return out, f.c.do(ctx, request{method: "PUT", path: f.path, query: url.Values{"path": {path}}, bytes: data}, out)
}

// Download returns a file's bytes.
func (f *Files) Download(ctx context.Context, path string) ([]byte, error) {
	var data []byte
	err := f.c.do(ctx, request{method: "GET", path: f.path, query: url.Values{"path": {path}}, rawOut: &data}, nil)
	return data, err
}

func (pc *Computer) Agent() *Agent {
	return &Agent{c: pc.c, path: pc.path() + "/agent", runs: pc.path() + "/runs"}
}

// ComputerOptions apply when a computer is created; later calls return it unchanged.
type ComputerOptions struct {
	Blueprint string         `json:"blueprint,omitempty"`
	Labels    []string       `json:"labels,omitempty"`
	Internet  *bool          `json:"internet,omitempty"`
	Metadata  map[string]any `json:"metadata,omitempty"`
}

// Computer returns the computer for this agent id. The first call creates it with opts; every later call returns
// the same computer unchanged. Use Computer.Update to change it.
func (c *Client) Computer(ctx context.Context, agentID string, opts *ComputerOptions) (*Computer, error) {
	body := map[string]any{"agent_id": agentID}
	if opts != nil {
		if opts.Blueprint != "" {
			body["blueprint"] = opts.Blueprint
		}
		if opts.Labels != nil {
			body["labels"] = opts.Labels
		}
		if opts.Internet != nil {
			body["internet"] = *opts.Internet
		}
		if opts.Metadata != nil {
			body["metadata"] = opts.Metadata
		}
	}
	pc := &Computer{c: c}
	return pc, c.do(ctx, request{method: "POST", path: "/computers", body: body, retry: yes()}, pc)
}

// GetComputer returns the computer for this agent id without creating one. It fails with ErrNotFound.
func (c *Client) GetComputer(ctx context.Context, agentID string) (*Computer, error) {
	pc := &Computer{c: c}
	return pc, c.do(ctx, request{method: "GET", path: "/computers/" + seg(agentID)}, pc)
}

// ComputerPage is one page of computers. Pass Next as After for the following page; it is empty on the last.
type ComputerPage struct {
	Data []*Computer `json:"data"`
	Next string      `json:"next"`
}

// ListComputers returns a page of computers in agent id order; label filters to those that carry it.
func (c *Client) ListComputers(ctx context.Context, label, after string, limit int) (*ComputerPage, error) {
	q := url.Values{}
	if label != "" {
		q.Set("label", label)
	}
	if after != "" {
		q.Set("after", after)
	}
	if limit > 0 {
		q.Set("limit", strconv.Itoa(limit))
	}
	var page ComputerPage
	if err := c.do(ctx, request{method: "GET", path: "/computers", query: q}, &page); err != nil {
		return nil, err
	}
	for _, pc := range page.Data {
		pc.c = c
	}
	return &page, nil
}

// Refresh reloads the computer.
func (pc *Computer) Refresh(ctx context.Context) error {
	return pc.c.do(ctx, request{method: "GET", path: pc.path()}, pc)
}

// ComputerChanges are the settings Update can change.
type ComputerChanges struct {
	Internet *bool          `json:"internet,omitempty"`
	Metadata map[string]any `json:"metadata,omitempty"`
}

// Update changes the computer's settings.
func (pc *Computer) Update(ctx context.Context, ch ComputerChanges) error {
	return pc.c.do(ctx, request{method: "PATCH", path: pc.path(), body: ch, retry: yes()}, pc)
}

// Upgrade moves a computer to its blueprint's newest image. Files and data stay.
func (pc *Computer) Upgrade(ctx context.Context) error {
	return pc.c.do(ctx, request{method: "POST", path: pc.path() + "/upgrade"}, pc)
}

// Delete deletes the computer and everything on it. The agent id can be used again afterwards.
func (pc *Computer) Delete(ctx context.Context) error {
	return pc.c.do(ctx, request{method: "DELETE", path: pc.path()}, nil)
}

// MCPServer is where a computer serves its tools over MCP (Streamable HTTP).
type MCPServer struct {
	URL     string
	Headers map[string]string
}

// MCP returns the computer's MCP server, to hand its tools to your agent. It fails with ErrNotAvailable until the
// computer serves tools.
func (pc *Computer) MCP() (MCPServer, error) {
	if pc.MCPURL == nil || *pc.MCPURL == "" {
		return MCPServer{}, &Error{Status: 503, Code: "not_available", Message: "this computer isn't serving tools yet; try again in a moment"}
	}
	// The computer's own key opens this computer only; give an agent that, not your API key.
	key := pc.c.apiKey
	if pc.MCPKey != nil && *pc.MCPKey != "" {
		key = *pc.MCPKey
	}
	return MCPServer{URL: *pc.MCPURL, Headers: map[string]string{"Authorization": "Bearer " + key}}, nil
}

// Secret is a secret's name and where it applies. Values are never returned.
type Secret struct {
	Name      string  `json:"name"`
	Kind      string  `json:"kind"`  // "value" or "totp"
	Scope     string  `json:"scope"` // "computer" or "organization"
	UpdatedAt *string `json:"updated_at"`
}

// Secrets by name. Values go in and are never returned.
type Secrets struct {
	c    *Client
	base string
}

// Set stores a value. kind is "value" (default when empty) or "totp".
func (s *Secrets) Set(ctx context.Context, name, value, kind string) (*Secret, error) {
	if kind == "" {
		kind = "value"
	}
	var out Secret
	return &out, s.c.do(ctx, request{method: "PUT", path: s.base + "/" + seg(name), body: map[string]string{"value": value, "kind": kind}}, &out)
}

// List returns the names that can be used.
func (s *Secrets) List(ctx context.Context) ([]Secret, error) {
	var out struct {
		Data []Secret `json:"data"`
	}
	return out.Data, s.c.do(ctx, request{method: "GET", path: s.base}, &out)
}

// Delete removes a secret.
func (s *Secrets) Delete(ctx context.Context, name string) error {
	return s.c.do(ctx, request{method: "DELETE", path: s.base + "/" + seg(name)}, nil)
}

// Blueprints are the images new computers start from.
type Blueprints struct{ c *Client }

// Blueprint as the API returns it.
type Blueprint = map[string]any

// List returns the default blueprint and your own.
func (b *Blueprints) List(ctx context.Context) ([]Blueprint, error) {
	var out struct {
		Data []Blueprint `json:"data"`
	}
	return out.Data, b.c.do(ctx, request{method: "GET", path: "/blueprints"}, &out)
}

// Get returns one blueprint, with its init script and newest image build.
func (b *Blueprints) Get(ctx context.Context, slug string) (Blueprint, error) {
	var out Blueprint
	return out, b.c.do(ctx, request{method: "GET", path: "/blueprints/" + seg(slug)}, &out)
}

// BlueprintSpec creates or updates a blueprint. A changed init script queues a new image build.
type BlueprintSpec struct {
	InitScript  string   `json:"init_script,omitempty"`
	Description string   `json:"description,omitempty"`
	Tools       []string `json:"tools,omitempty"`
	Internet    *bool    `json:"internet,omitempty"`
	SecretNames []string `json:"secret_names,omitempty"`
	Note        string   `json:"note,omitempty"`
}

// Put creates or updates a blueprint.
func (b *Blueprints) Put(ctx context.Context, slug string, spec BlueprintSpec) (Blueprint, error) {
	var out Blueprint
	return out, b.c.do(ctx, request{method: "PUT", path: "/blueprints/" + seg(slug), body: spec}, &out)
}

// EventPage is one page of events, newest first. Pass Next as before for the following page.
type EventPage struct {
	Data []map[string]any `json:"data"`
	Next string           `json:"next"`
}

// Events returns events, newest first. agentID and eventType filter when not empty.
func (c *Client) Events(ctx context.Context, agentID, eventType, before string, limit int) (*EventPage, error) {
	q := url.Values{}
	for k, v := range map[string]string{"agent_id": agentID, "type": eventType, "before": before} {
		if v != "" {
			q.Set(k, v)
		}
	}
	if limit > 0 {
		q.Set("limit", strconv.Itoa(limit))
	}
	var page EventPage
	return &page, c.do(ctx, request{method: "GET", path: "/events", query: q}, &page)
}

// Usage returns a month's usage and cost. month is YYYY-MM (empty for this month); by is "", "day" or "computer".
func (c *Client) Usage(ctx context.Context, month, by string) (map[string]any, error) {
	q := url.Values{}
	if month != "" {
		q.Set("month", month)
	}
	if by != "" {
		q.Set("by", by)
	}
	var out map[string]any
	return out, c.do(ctx, request{method: "GET", path: "/usage", query: q}, &out)
}

// Invoices returns issued invoices, newest first.
func (c *Client) Invoices(ctx context.Context) ([]map[string]any, error) {
	var out struct {
		Data []map[string]any `json:"data"`
	}
	return out.Data, c.do(ctx, request{method: "GET", path: "/invoices"}, &out)
}
