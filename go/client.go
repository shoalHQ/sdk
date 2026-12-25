// Package shoal gives each of your AI agents its own computer.
//
//	client, err := shoal.New() // reads SHOAL_API_KEY
//	pc, err := client.Computer(ctx, "agent-0042", &shoal.ComputerOptions{Blueprint: "bookkeeper"})
//
// It has no dependencies beyond the standard library.
package shoal

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math/rand"
	"net/http"
	"net/url"
	"os"
	"strings"
	"time"
)

// Version of this SDK, sent in the User-Agent header.
const Version = "0.3.10"

// DefaultBaseURL is Shoal's API.
const DefaultBaseURL = "https://dev.useshoal.com/api/v1"

// Error is an error from the Shoal API, or from talking to it.
type Error struct {
	Status  int    // HTTP status; 0 when Shoal couldn't be reached
	Code    string // for example "invalid_request", "not_found", "refused"
	Message string
	Body    []byte
}

func (e *Error) Error() string {
	if e.Status == 0 {
		return "shoal: " + e.Message
	}
	return fmt.Sprintf("shoal: %d %s: %s", e.Status, e.Code, e.Message)
}

// Sentinels to test errors with errors.Is.
var (
	ErrAuthentication = errors.New("shoal: the API key is missing, wrong or revoked")               // 401
	ErrInvalidRequest = errors.New("shoal: something in the request isn't valid")                   // 400
	ErrNotFound       = errors.New("shoal: no such computer, blueprint, secret or run")             // 404
	ErrConflict       = errors.New("shoal: not possible in the computer's current state")           // 409
	ErrRefused        = errors.New("shoal: refused, for example a run while the agent is off")      // 422
	ErrNotAvailable   = errors.New("shoal: not available right now; safe to try again later")       // 503
	ErrConnection     = errors.New("shoal: couldn't reach Shoal")                                   // network
	ErrSignature      = errors.New("shoal: a callback's signature didn't match, or it was too old") // callbacks
)

// Is lets errors.Is match an *Error against the sentinels above.
func (e *Error) Is(target error) bool {
	switch target {
	case ErrAuthentication:
		return e.Status == 401
	case ErrInvalidRequest:
		return e.Status == 400
	case ErrNotFound:
		return e.Status == 404
	case ErrConflict:
		return e.Status == 409
	case ErrRefused:
		return e.Status == 422
	case ErrNotAvailable:
		return e.Status == 503
	case ErrConnection:
		return e.Status == 0
	}
	return false
}

// Option changes how a Client is made.
type Option func(*Client)

// WithAPIKey sets the API key. By default it is read from SHOAL_API_KEY.
func WithAPIKey(key string) Option { return func(c *Client) { c.apiKey = key } }

// WithBaseURL points the client at another Shoal API. By default SHOAL_BASE_URL, then DefaultBaseURL.
func WithBaseURL(u string) Option { return func(c *Client) { c.baseURL = strings.TrimRight(u, "/") } }

// WithHTTPClient uses your own *http.Client, for timeouts, proxies or tests.
func WithHTTPClient(h *http.Client) Option { return func(c *Client) { c.http = h } }

// WithMaxRetries sets how often requests that are safe to repeat are retried. Default 2.
func WithMaxRetries(n int) Option { return func(c *Client) { c.maxRetries = n } }

// Client is the Shoal API. It is safe for concurrent use.
type Client struct {
	apiKey     string
	baseURL    string
	http       *http.Client
	maxRetries int

	// Secrets for every computer in the organization.
	Secrets *Secrets
	// Blueprints: the images new computers start from.
	Blueprints *Blueprints
}

// New makes a client. It fails when there is no API key.
func New(opts ...Option) (*Client, error) {
	c := &Client{
		apiKey:     os.Getenv("SHOAL_API_KEY"),
		baseURL:    strings.TrimRight(firstNonEmpty(os.Getenv("SHOAL_BASE_URL"), DefaultBaseURL), "/"),
		http:       &http.Client{Timeout: 30 * time.Second},
		maxRetries: 2,
	}
	for _, o := range opts {
		o(c)
	}
	if c.apiKey == "" {
		return nil, &Error{Message: "pass WithAPIKey or set SHOAL_API_KEY; create a key in the dashboard under Settings → API keys"}
	}
	c.Secrets = &Secrets{c: c, base: "/secrets"}
	c.Blueprints = &Blueprints{c: c}
	return c, nil
}

func firstNonEmpty(v ...string) string {
	for _, s := range v {
		if s != "" {
			return s
		}
	}
	return ""
}

type request struct {
	method string
	path   string
	query  url.Values
	body   any
	retry  *bool
	// bytes, when set, is sent as the body in place of JSON; rawOut, when set, receives the answer's bytes.
	bytes  []byte
	rawOut *[]byte
	// long, when set, replaces the client's timeout: a browser action may wait on the page.
	long time.Duration
}

// do sends a request and decodes a JSON answer into out (when out is not nil).
func (c *Client) do(ctx context.Context, r request, out any) error {
	retry := r.method == http.MethodGet || r.method == http.MethodPut || r.method == http.MethodDelete
	if r.retry != nil {
		retry = *r.retry
	}
	attempts := 1
	if retry {
		attempts += c.maxRetries
	}
	u := c.baseURL + r.path
	if len(r.query) > 0 {
		u += "?" + r.query.Encode()
	}
	var payload []byte
	contentType := "application/json"
	if r.bytes != nil {
		payload, contentType = r.bytes, "application/octet-stream"
	} else if r.body != nil {
		var err error
		if payload, err = json.Marshal(r.body); err != nil {
			return err
		}
	}
	for attempt := 0; ; attempt++ {
		var body io.Reader
		if payload != nil {
			body = bytes.NewReader(payload)
		}
		req, err := http.NewRequestWithContext(ctx, r.method, u, body)
		if err != nil {
			return err
		}
		req.Header.Set("Authorization", "Bearer "+c.apiKey)
		req.Header.Set("User-Agent", "shoal-go/"+Version)
		if payload != nil {
			req.Header.Set("Content-Type", contentType)
		}
		h := c.http
		if r.long > 0 {
			hc := *c.http
			hc.Timeout = r.long
			h = &hc
		}
		res, err := h.Do(req)
		if err != nil {
			if attempt+1 < attempts && ctx.Err() == nil {
				if sleepCtx(ctx, backoff(attempt)) == nil {
					continue
				}
			}
			return &Error{Message: "couldn't reach Shoal: " + err.Error()}
		}
		data, err := io.ReadAll(res.Body)
		res.Body.Close()
		if err != nil {
			return &Error{Message: "couldn't read Shoal's answer: " + err.Error()}
		}
		if (res.StatusCode == 429 || res.StatusCode == 500 || res.StatusCode == 502 || res.StatusCode == 504) && attempt+1 < attempts {
			if sleepCtx(ctx, backoff(attempt)) == nil {
				continue
			}
		}
		if res.StatusCode >= 400 {
			return errorFor(res.StatusCode, data)
		}
		if r.rawOut != nil {
			*r.rawOut = data
			return nil
		}
		if out == nil || res.StatusCode == 204 || len(data) == 0 {
			return nil
		}
		return json.Unmarshal(data, out)
	}
}

func errorFor(status int, data []byte) *Error {
	var b struct {
		Error struct {
			Code    string `json:"code"`
			Message string `json:"message"`
		} `json:"error"`
	}
	_ = json.Unmarshal(data, &b)
	msg := b.Error.Message
	if msg == "" {
		msg = fmt.Sprintf("Shoal answered %d", status)
	}
	return &Error{Status: status, Code: b.Error.Code, Message: msg, Body: data}
}

func backoff(attempt int) time.Duration {
	d := 500 * time.Millisecond << attempt
	if d > 8*time.Second {
		d = 8 * time.Second
	}
	return time.Duration(float64(d) * (0.5 + rand.Float64()/2))
}

func sleepCtx(ctx context.Context, d time.Duration) error {
	t := time.NewTimer(d)
	defer t.Stop()
	select {
	case <-ctx.Done():
		return ctx.Err()
	case <-t.C:
		return nil
	}
}

func seg(s string) string { return url.PathEscape(s) }

func yes() *bool { t := true; return &t }
