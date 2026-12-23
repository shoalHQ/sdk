package shoal

import (
	"context"
	"encoding/json"
	"errors"
	"math/rand"
	"net/http"
	"net/url"
	"sync"
	"time"
)

const (
	streamPingEvery = 30 * time.Second // the server answers the text "ping" with "pong"
	streamIdleLimit = 75 * time.Second // no message for this long: the connection is gone, make a new one
	streamSeenMax   = 1000             // a reconnect replays from the last event, so a few can come twice
)

// StreamOptions says which events a Stream receives. All are optional.
type StreamOptions struct {
	AgentID string   // only this agent's computer
	Types   []string // event types ("mail.received") or families ("agent.*")
	After   string   // start after this event id: pick up where an earlier stream stopped
	// OnConnect is called each time the connection is made, the first time and after a reconnect.
	OnConnect func()
}

// Stream is the organization's events as they happen, over one WebSocket the SDK keeps open. A dropped
// connection is made again and picks up after the last event received, so nothing is missed and nothing comes
// twice.
//
//	s := client.Stream(ctx, shoal.StreamOptions{Types: []string{"mail.received", "agent.*"}})
//	defer s.Close()
//	for s.Next() {
//		e := s.Event()
//		fmt.Println(e.Type, e.Data)
//	}
//	if err := s.Err(); err != nil { ... }
type Stream struct {
	c      *Client
	ctx    context.Context
	cancel context.CancelFunc
	opts   StreamOptions

	mu      sync.Mutex
	ws      *wsConn
	event   Event
	err     error
	seen    map[string]bool
	order   []string
	backoff time.Duration

	// LastEventID is the id of the last event received.
	LastEventID string
}

// ComputerSession is a short-lived token for one computer, to hand to an app.
type ComputerSession struct {
	Token     string `json:"token"`
	ExpiresAt string `json:"expires_at"`
	AgentID   string `json:"agent_id"`
	MCPURL    string `json:"mcp_url"`
}

// ComputerSession makes a token for one computer, to hand to an app: it can use the computer's MCP server, drive
// its agent and open its live events, and nothing else in the organization. ttlSecs is 60 to 86400 (0: one
// hour); rotating the computer's MCP key ends every session.
func (c *Client) ComputerSession(ctx context.Context, agentID string, ttlSecs int) (*ComputerSession, error) {
	body := map[string]any{}
	if ttlSecs > 0 {
		body["ttl_secs"] = ttlSecs
	}
	var s ComputerSession
	if err := c.do(ctx, request{method: http.MethodPost, path: "/computers/" + url.PathEscape(agentID) + "/sessions", body: body}, &s); err != nil {
		return nil, err
	}
	return &s, nil
}

// StreamLink is a connect link for live events, to hand to an app or browser.
type StreamLink struct {
	URL       string `json:"url"`
	ExpiresAt string `json:"expires_at"`
}

// StreamLink makes a connect link for live events, good for one minute, to hand to an app or browser: it opens
// it with the mobile or browser SDK and never sees your key. The agent and types are signed into the link, so it
// can never receive more. Any argument may be empty.
func (c *Client) StreamLink(ctx context.Context, agentID string, types []string, after string) (*StreamLink, error) {
	body := map[string]any{}
	if agentID != "" {
		body["agent_id"] = agentID
	}
	if len(types) > 0 {
		body["types"] = types
	}
	if after != "" {
		body["after"] = after
	}
	var link StreamLink
	yes := true
	if err := c.do(ctx, request{method: http.MethodPost, path: "/stream", body: body, retry: &yes}, &link); err != nil {
		return nil, err
	}
	return &link, nil
}

// Stream opens the organization's live events. It connects on the first Next.
func (c *Client) Stream(ctx context.Context, opts StreamOptions) *Stream {
	ctx, cancel := context.WithCancel(ctx)
	return &Stream{c: c, ctx: ctx, cancel: cancel, opts: opts, seen: map[string]bool{}, backoff: 500 * time.Millisecond, LastEventID: opts.After}
}

// Stream opens this computer's live events.
func (pc *Computer) Stream(ctx context.Context, opts StreamOptions) *Stream {
	opts.AgentID = pc.AgentID
	return pc.c.Stream(ctx, opts)
}

// Next waits for the next event. It returns false once the stream is closed, its context ends, or it meets an
// error that trying again won't fix (a revoked key, a bad filter): see Err.
func (s *Stream) Next() bool {
	for {
		if s.ctx.Err() != nil {
			s.drop()
			return false
		}
		if s.ws == nil {
			if err := s.connect(); err != nil {
				s.err = err
				return false
			}
			continue
		}
		text, err := s.ws.readText(streamIdleLimit)
		if err != nil {
			s.drop()
			s.sleep()
			continue
		}
		if text == "pong" {
			continue
		}
		var m struct {
			Op    string `json:"op"`
			Event Event  `json:"event"`
		}
		if json.Unmarshal([]byte(text), &m) != nil {
			continue
		}
		switch m.Op {
		case "hello":
			s.backoff = 500 * time.Millisecond
			if s.opts.OnConnect != nil {
				s.opts.OnConnect()
			}
		case "event":
			id := m.Event.ID
			if id == "" || s.seen[id] {
				continue
			}
			s.seen[id] = true
			s.order = append(s.order, id)
			if len(s.order) > streamSeenMax {
				delete(s.seen, s.order[0])
				s.order = s.order[1:]
			}
			s.LastEventID = id
			s.event = m.Event
			return true
		}
	}
}

// Event is the event Next found.
func (s *Stream) Event() Event { return s.event }

// Err is why the stream stopped, or nil when it was closed.
func (s *Stream) Err() error { return s.err }

// SetFilter changes what the stream receives, now and after any reconnect.
func (s *Stream) SetFilter(agentID string, types []string) {
	s.mu.Lock()
	s.opts.AgentID, s.opts.Types = agentID, types
	ws := s.ws
	s.mu.Unlock()
	if ws != nil {
		b, _ := json.Marshal(map[string]any{"op": "filter", "agent_id": nullable(agentID), "types": types})
		ws.sendText(string(b)) // on failure the reconnect sends it
	}
}

// Close ends the stream; a Next waiting on it returns false.
func (s *Stream) Close() error {
	s.cancel()
	s.drop()
	return nil
}

func nullable(s string) any {
	if s == "" {
		return nil
	}
	return s
}

// connect returns an error only when trying again won't help.
func (s *Stream) connect() error {
	s.mu.Lock()
	body := map[string]any{}
	if s.opts.AgentID != "" {
		body["agent_id"] = s.opts.AgentID
	}
	if len(s.opts.Types) > 0 {
		body["types"] = s.opts.Types
	}
	if s.LastEventID != "" {
		body["after"] = s.LastEventID
	}
	s.mu.Unlock()
	var link struct {
		URL string `json:"url"`
	}
	yes := true
	err := s.c.do(s.ctx, request{method: http.MethodPost, path: "/stream", body: body, retry: &yes}, &link)
	if err != nil {
		if errors.Is(err, ErrAuthentication) || errors.Is(err, ErrInvalidRequest) || errors.Is(err, ErrNotFound) {
			return err
		}
		s.sleep()
		return nil
	}
	dctx, cancel := context.WithTimeout(s.ctx, 15*time.Second)
	ws, err := dialWS(dctx, link.URL)
	cancel()
	if err != nil {
		s.sleep()
		return nil
	}
	s.mu.Lock()
	s.ws = ws
	s.mu.Unlock()
	go func() {
		t := time.NewTicker(streamPingEvery)
		defer t.Stop()
		for {
			select {
			case <-s.ctx.Done():
				s.drop() // unblocks a Next waiting on the read
				return
			case <-t.C:
				s.mu.Lock()
				cur := s.ws
				s.mu.Unlock()
				if cur != ws || ws.sendText("ping") != nil {
					return
				}
			}
		}
	}()
	return nil
}

func (s *Stream) drop() {
	s.mu.Lock()
	ws := s.ws
	s.ws = nil
	s.mu.Unlock()
	if ws != nil {
		ws.close()
	}
}

func (s *Stream) sleep() {
	wait := time.Duration(float64(s.backoff) * (0.5 + rand.Float64()/2))
	if s.backoff *= 2; s.backoff > 30*time.Second {
		s.backoff = 30 * time.Second
	}
	select {
	case <-time.After(wait):
	case <-s.ctx.Done():
	}
}
