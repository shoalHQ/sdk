package shoal

import (
	"context"
	"encoding/base64"
	"time"
)

// Browser is a computer's browser, driven from your code: the same actions Shoal's agent has. A stopped browser starts
// for an action. Name an element by "ref" (from Snapshot), "text", or "x" and "y".
type Browser struct {
	c    *Client
	path string
}

// BrowserStatus is whether the browser runs, its tabs and who is in control ("agent" or "person").
type BrowserStatus struct {
	State          string  `json:"state"`
	Tabs           int     `json:"tabs"`
	Controller     string  `json:"controller"`
	RunningSince   *string `json:"running_since"`
	LastActiveAt   *string `json:"last_active_at"`
	IdleStopMins   *int    `json:"idle_stop_minutes"`
	MemoryBytes    int64   `json:"memory_bytes"`
	DownloadsBytes int64   `json:"downloads_bytes"`
	SavedBytes     int64   `json:"saved_bytes"`
}

// LiveView is a page a person can open or embed for 10 minutes, to watch the browser or take control of it. URL carries
// the token in its #fragment; SocketURL is the live view WebSocket, for apps that draw it themselves with Token.
type LiveView struct {
	URL       string    `json:"url"`
	SocketURL string    `json:"socket_url"`
	Token     string    `json:"token"`
	Mode      string    `json:"mode"`
	ExpiresAt *string   `json:"expires_at"`
	Viewport  *Viewport `json:"viewport"`
	Restarted bool      `json:"restarted"`
}

// Viewport is the browser's window: a phone's with Mobile (touch and a 2x scale by default).
type Viewport struct {
	Width  int      `json:"width"`
	Height int      `json:"height"`
	Mobile bool     `json:"mobile,omitempty"`
	Touch  *bool    `json:"touch,omitempty"`
	Scale  *float64 `json:"scale,omitempty"`
}

// actionTimeout is just above the longest wait an action may hold for on the computer.
const actionTimeout = 130 * time.Second

func (pc *Computer) Browser() *Browser { return &Browser{c: pc.c, path: pc.path() + "/browser"} }

func (b *Browser) Status(ctx context.Context) (*BrowserStatus, error) {
	out := &BrowserStatus{}
	return out, b.c.do(ctx, request{method: "GET", path: b.path}, out)
}

func (b *Browser) Start(ctx context.Context) error {
	return b.c.do(ctx, request{method: "POST", path: b.path + "/start", body: map[string]any{}}, nil)
}

func (b *Browser) Stop(ctx context.Context) error {
	return b.c.do(ctx, request{method: "POST", path: b.path + "/stop", body: map[string]any{}}, nil)
}

// LiveView makes a link for a person: mode "view" or "control".
func (b *Browser) LiveView(ctx context.Context, mode string) (*LiveView, error) {
	return b.LiveViewWith(ctx, mode, nil)
}

// LiveViewWith also sets the browser's window; a new viewport restarts the browser.
func (b *Browser) LiveViewWith(ctx context.Context, mode string, viewport *Viewport) (*LiveView, error) {
	if mode == "" {
		mode = "view"
	}
	body := map[string]any{"mode": mode}
	if viewport != nil {
		body["viewport"] = viewport
	}
	out := &LiveView{}
	return out, b.c.do(ctx, request{method: "POST", path: b.path + "/live_view", body: body}, out)
}

// Act runs one action, such as Act(ctx, "click", map[string]any{"text": "Sign in"}), answered as the browser gives it.
func (b *Browser) Act(ctx context.Context, action string, fields map[string]any) (map[string]any, error) {
	body := map[string]any{"action": action}
	for k, v := range fields {
		body[k] = v
	}
	out := map[string]any{}
	no := false
	return out, b.c.do(ctx, request{method: "POST", path: b.path + "/actions", body: body, long: actionTimeout, retry: &no}, &out)
}

func (b *Browser) Goto(ctx context.Context, url string) (map[string]any, error) {
	return b.Act(ctx, "navigate", map[string]any{"url": url})
}

// Snapshot is the page as text, each control with a ref to act on.
func (b *Browser) Snapshot(ctx context.Context) (map[string]any, error) {
	return b.Act(ctx, "snapshot", nil)
}

func (b *Browser) Click(ctx context.Context, target map[string]any) (map[string]any, error) {
	return b.Act(ctx, "click", target)
}

func (b *Browser) Type(ctx context.Context, value string, target map[string]any) (map[string]any, error) {
	f := map[string]any{"value": value}
	for k, v := range target {
		f[k] = v
	}
	return b.Act(ctx, "type", f)
}

func (b *Browser) ReadText(ctx context.Context, fields map[string]any) (map[string]any, error) {
	return b.Act(ctx, "read_text", fields)
}

// Screenshot is the page as an image's bytes; full takes the whole page.
func (b *Browser) Screenshot(ctx context.Context, full bool) ([]byte, error) {
	r, err := b.Act(ctx, "screenshot", map[string]any{"full": full, "format": "png"})
	if err != nil {
		return nil, err
	}
	data, _ := r["data"].(string)
	return base64.StdEncoding.DecodeString(data)
}
