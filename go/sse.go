package shoal

import (
	"bufio"
	"context"
	"encoding/json"
	"io"
	"net/http"
	"strconv"
	"strings"
	"time"
)

// StreamEvent is one piece of a live run (Run.Stream). Type "text": a piece of the reply as the model writes it
// (Thread, Text). Type "step": a whole step, as Events gives it (Step). The main agent's thread is "main"; a
// helper's is its id.
type StreamEvent struct {
	Type   string
	Thread string
	Text   string
	Step   RunEvent
}

// sse reads a server-sent event stream, calling fn with each frame's event and data. Comments are skipped.
func (c *Client) sse(ctx context.Context, path string, after int, fn func(event, data string) (stop bool, err error)) error {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, c.baseURL+path+"?after="+strconv.Itoa(after), nil)
	if err != nil {
		return err
	}
	req.Header.Set("Authorization", "Bearer "+c.apiKey)
	req.Header.Set("User-Agent", "shoal-go/"+Version)
	req.Header.Set("Accept", "text/event-stream")
	req.Header.Set("Last-Event-ID", strconv.Itoa(after))
	// The client's timeout covers the whole answer; a stream lasts as long as the run, so it is bound by ctx alone.
	h := *c.http
	h.Timeout = 0
	res, err := h.Do(req)
	if err != nil {
		return &Error{Message: "couldn't reach Shoal: " + err.Error()}
	}
	defer res.Body.Close()
	if res.StatusCode >= 400 {
		data, _ := io.ReadAll(res.Body)
		return errorFor(res.StatusCode, data)
	}
	sc := bufio.NewScanner(res.Body)
	sc.Buffer(make([]byte, 64*1024), 4*1024*1024)
	event, data := "message", []string{}
	flush := func() (bool, error) {
		if len(data) == 0 && event == "message" {
			return false, nil
		}
		stop, err := fn(event, strings.Join(data, "\n"))
		event, data = "message", data[:0]
		return stop, err
	}
	for sc.Scan() {
		line := strings.TrimSuffix(sc.Text(), "\r")
		if line == "" {
			if stop, err := flush(); stop || err != nil {
				return err
			}
			continue
		}
		if strings.HasPrefix(line, ":") {
			continue
		}
		name, value, _ := strings.Cut(line, ":")
		value = strings.TrimPrefix(value, " ")
		switch name {
		case "event":
			event = value
		case "data":
			data = append(data, value)
		}
	}
	if err := sc.Err(); err != nil && ctx.Err() == nil {
		return &Error{Message: "the stream from Shoal broke: " + err.Error()}
	}
	if ctx.Err() != nil {
		return ctx.Err()
	}
	_, err = flush()
	return err
}

// Stream follows the run live, calling fn with each step as it happens and, between them, the reply as the model
// writes it (Type "text"). Text pieces aren't stored: the whole reply still arrives as an "assistant" step. It returns
// when the run stops or waits for a person (an approval or a question), with the run refreshed, or when fn returns an
// error. Bound it with ctx.
func (r *Run) Stream(ctx context.Context, after int, fn func(StreamEvent) error) error {
	for {
		waits := false
		err := r.a.c.sse(ctx, r.path()+"/events", after, func(event, data string) (bool, error) {
			switch event {
			case "delta":
				var d struct{ Thread, Text string }
				if json.Unmarshal([]byte(data), &d) != nil {
					return false, nil
				}
				return false, fn(StreamEvent{Type: "text", Thread: orMain(d.Thread), Text: d.Text})
			case "event":
				var step RunEvent
				if json.Unmarshal([]byte(data), &step) != nil {
					return false, nil
				}
				if n, ok := step["seq"].(float64); ok {
					after = int(n)
				}
				thread, _ := step["thread"].(string)
				if err := fn(StreamEvent{Type: "step", Thread: orMain(thread), Step: step}); err != nil {
					return true, err
				}
				// A step that waits for a person: the run waits too, and the stream would idle until they answer.
				kind, _ := step["kind"].(string)
				if (kind == "approval" || kind == "question") && step["decision"] == nil && step["answer"] == nil {
					waits = true
					return true, nil
				}
			case "end":
				var e struct{ Next *int }
				if json.Unmarshal([]byte(data), &e) == nil && e.Next != nil {
					after = *e.Next
				}
			}
			return false, nil
		})
		if err != nil {
			return err
		}
		if err := r.Refresh(ctx); err != nil {
			return err
		}
		if r.Finished() || r.State == "approval" || r.State == "question" {
			return nil
		}
		if !waits {
			if err := sleepCtx(ctx, 500*time.Millisecond); err != nil {
				return err
			}
		}
	}
}

func orMain(thread string) string {
	if thread == "" {
		return "main"
	}
	return thread
}
