package shoal

import (
	"context"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

type call struct {
	Method, Path, Query string
	Body                map[string]any
}

// stub answers by "METHOD /path" with a status and a JSON body, and records each call.
func stub(t *testing.T, routes map[string]func(body map[string]any, r *http.Request) (int, any)) (*Client, *[]call) {
	t.Helper()
	calls := &[]call{}
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var body map[string]any
		if b, _ := io.ReadAll(r.Body); len(b) > 0 {
			_ = json.Unmarshal(b, &body)
		}
		*calls = append(*calls, call{r.Method, strings.TrimPrefix(r.URL.Path, "/api/v1"), r.URL.RawQuery, body})
		h, ok := routes[r.Method+" "+strings.TrimPrefix(r.URL.Path, "/api/v1")]
		if !ok {
			w.WriteHeader(404)
			fmt.Fprint(w, `{"error":{"code":"not_found","message":"no route"}}`)
			return
		}
		status, out := h(body, r)
		w.WriteHeader(status)
		_ = json.NewEncoder(w).Encode(out)
	}))
	t.Cleanup(srv.Close)
	c, err := New(WithAPIKey("sk_test"), WithBaseURL(srv.URL+"/api/v1"), WithMaxRetries(0))
	if err != nil {
		t.Fatal(err)
	}
	return c, calls
}

func fixed(status int, out any) func(map[string]any, *http.Request) (int, any) {
	return func(map[string]any, *http.Request) (int, any) { return status, out }
}

var pcJSON = map[string]any{"id": "cmp_1", "agent_id": "a1", "status": "idle"}

func TestComputerAndSecrets(t *testing.T) {
	c, calls := stub(t, map[string]func(map[string]any, *http.Request) (int, any){
		"POST /computers":                 fixed(201, pcJSON),
		"PUT /computers/a1/secrets/TOKEN": fixed(200, map[string]any{"name": "TOKEN", "kind": "value", "scope": "computer"}),
		"GET /computers/missing":          fixed(404, map[string]any{"error": map[string]any{"code": "not_found", "message": "Computer for agent missing not found"}}),
	})
	ctx := context.Background()
	pc, err := c.Computer(ctx, "a1", &ComputerOptions{Blueprint: "books"})
	if err != nil || pc.AgentID != "a1" {
		t.Fatalf("computer: %v %+v", err, pc)
	}
	if (*calls)[0].Body["blueprint"] != "books" {
		t.Fatalf("blueprint not sent: %+v", (*calls)[0].Body)
	}
	if _, err := pc.Secrets().Set(ctx, "TOKEN", "v", ""); err != nil {
		t.Fatal(err)
	}
	if (*calls)[1].Body["kind"] != "value" {
		t.Fatalf("kind: %+v", (*calls)[1].Body)
	}
	_, err = c.GetComputer(ctx, "missing")
	if !errors.Is(err, ErrNotFound) {
		t.Fatalf("want ErrNotFound, got %v", err)
	}
	if _, err := pc.MCP(); !errors.Is(err, ErrNotAvailable) {
		t.Fatalf("want ErrNotAvailable, got %v", err)
	}
}

func TestAgentRunWaitApprove(t *testing.T) {
	states := []string{"running", "approval", "waiting"}
	c, calls := stub(t, map[string]func(map[string]any, *http.Request) (int, any){
		"POST /computers":         fixed(200, pcJSON),
		"PUT /computers/a1/agent": fixed(200, map[string]any{"enabled": true, "settings": map[string]any{"provider": "openai", "model": "m"}}),
		"PUT /computers/a1/mcp-servers": func(b map[string]any, _ *http.Request) (int, any) {
			return 200, map[string]any{"servers": []any{map[string]any{"name": "crm", "url": "https://crm.test/mcp", "status": "Ready"}}}
		},
		"POST /computers/a1/runs": fixed(201, map[string]any{"id": "r1", "state": "queued"}),
		"GET /computers/a1/runs/r1": func(map[string]any, *http.Request) (int, any) {
			st := states[0]
			if len(states) > 1 {
				states = states[1:]
			}
			run := map[string]any{"id": "r1", "state": st}
			if st == "approval" {
				run["approvals"] = []any{map[string]any{"id": "ap1", "tool": "browser"}}
			}
			if st == "waiting" {
				run["answer"] = "42"
			}
			return 200, run
		},
		"POST /computers/a1/runs/r1/approvals/ap1": fixed(200, map[string]any{"id": "r1", "state": "running"}),
		"GET /computers/a1/runs/r1/events": func(_ map[string]any, r *http.Request) (int, any) {
			if r.URL.Query().Get("after") == "0" {
				return 200, map[string]any{"events": []any{map[string]any{"seq": 1, "kind": "assistant", "text": "hi"}}, "next": 1}
			}
			return 200, map[string]any{"events": []any{}, "next": 1}
		},
	})
	ctx := context.Background()
	pc, _ := c.Computer(ctx, "a1", nil)
	ag := pc.Agent()
	if _, err := ag.Configure(ctx, AgentSettings{Provider: "openai", Model: "m", WakeOn: []string{"mail"}}); err != nil {
		t.Fatal(err)
	}
	if got := (*calls)[1].Body; got["provider"] != "openai" || got["wake_on"].([]any)[0] != "mail" {
		t.Fatalf("configure body: %+v", got)
	}
	servers, err := pc.SetMCPServers(ctx, []RemoteMCPServer{{Name: "crm", URL: "https://crm.test/mcp", Headers: map[string]string{"Authorization": "Bearer {{secret:CRM}}"}}})
	if err != nil || servers[0].Status != "Ready" {
		t.Fatalf("mcp: %v %+v", err, servers)
	}
	run, err := ag.Run(ctx, "What is 6 x 7?", "")
	if err != nil {
		t.Fatal(err)
	}
	if err := run.Wait(ctx, time.Millisecond); err != nil || run.State != "approval" {
		t.Fatalf("wait 1: %v %s", err, run.State)
	}
	if err := run.Approve(ctx, "", ""); err != nil {
		t.Fatal(err)
	}
	if err := run.Wait(ctx, time.Millisecond); err != nil || run.Text() != "42" {
		t.Fatalf("wait 2: %v %q", err, run.Text())
	}
	var steps []RunEvent
	if err := run.Follow(ctx, func(e RunEvent) error { steps = append(steps, e); return nil }); err != nil || steps[0]["text"] != "hi" {
		t.Fatalf("follow: %v %+v", err, steps)
	}
}

func TestRunFailureAndRefusal(t *testing.T) {
	c, _ := stub(t, map[string]func(map[string]any, *http.Request) (int, any){
		"POST /computers":           fixed(200, pcJSON),
		"POST /computers/a1/runs":   fixed(422, map[string]any{"error": map[string]any{"code": "refused", "message": "agent is off"}}),
		"GET /computers/a1/runs/r2": fixed(200, map[string]any{"id": "r2", "state": "failed", "error": "model key rejected"}),
	})
	ctx := context.Background()
	pc, _ := c.Computer(ctx, "a1", nil)
	if _, err := pc.Agent().Run(ctx, "hi", ""); !errors.Is(err, ErrRefused) {
		t.Fatalf("want ErrRefused, got %v", err)
	}
	run, _ := pc.Agent().GetRun(ctx, "r2")
	var failed *RunFailedError
	if err := run.Wait(ctx, time.Millisecond); !errors.As(err, &failed) || !strings.Contains(err.Error(), "model key rejected") {
		t.Fatalf("want RunFailedError, got %v", err)
	}
}

func TestVerifyCallback(t *testing.T) {
	body := []byte(`{"id":"evt_1","type":"mail.received","org":"acme","agent_id":"a1","created_at":"2026-12-14T00:00:00Z","data":{"x":1}}`)
	sign := func(ts int64, secret string) string {
		m := hmac.New(sha256.New, []byte(secret))
		fmt.Fprintf(m, "%d.%s", ts, body)
		return fmt.Sprintf("t=%d,v1=%s", ts, hex.EncodeToString(m.Sum(nil)))
	}
	now := time.Now().UnixMilli()
	e, err := VerifyCallback(body, sign(now, "whsec_test"), "whsec_test", 0)
	if err != nil || e.Type != "mail.received" {
		t.Fatalf("good: %v %+v", err, e)
	}
	for _, sig := range []string{sign(now, "whsec_other"), sign(now-600_000, "whsec_test"), "", "nonsense"} {
		if _, err := VerifyCallback(body, sig, "whsec_test", 0); !errors.Is(err, ErrSignature) {
			t.Fatalf("want ErrSignature for %q, got %v", sig, err)
		}
	}
}

func TestQuestionAndReply(t *testing.T) {
	states := []string{"running", "question", "waiting"}
	c, calls := stub(t, map[string]func(map[string]any, *http.Request) (int, any){
		"POST /computers":         fixed(200, pcJSON),
		"POST /computers/a1/runs": fixed(201, map[string]any{"id": "r1", "state": "queued"}),
		"GET /computers/a1/runs/r1": func(map[string]any, *http.Request) (int, any) {
			st := states[0]
			if len(states) > 1 {
				states = states[1:]
			}
			out := map[string]any{"id": "r1", "state": st}
			if st == "question" {
				out["questions"] = []any{map[string]any{"id": "q1", "question": "Which colour?", "choices": []string{"red", "blue"}}}
			}
			if st == "waiting" {
				out["answer"] = "blue"
			}
			return 200, out
		},
		"POST /computers/a1/runs/r1/questions/q1": func(b map[string]any, _ *http.Request) (int, any) {
			if b["answer"] != "red" && b["answer"] != "blue" {
				return 422, map[string]any{"error": map[string]any{"code": "refused", "message": "not one of the choices"}}
			}
			return 200, map[string]any{"id": "r1", "state": "running"}
		},
	})
	ctx := context.Background()
	pc, err := c.Computer(ctx, "a1", nil)
	if err != nil {
		t.Fatal(err)
	}
	run, err := pc.Agent().Run(ctx, "Ask me a colour", "")
	if err != nil {
		t.Fatal(err)
	}
	if err := run.Wait(ctx, time.Millisecond); err != nil || run.State != "question" || run.Questions[0].Choices[1] != "blue" {
		t.Fatalf("wait: %v %s %+v", err, run.State, run.Questions)
	}
	if err := run.Reply(ctx, "q1", "green"); !errors.Is(err, ErrRefused) {
		t.Fatalf("green: %v", err)
	}
	if err := run.Reply(ctx, "", "blue"); err != nil {
		t.Fatal(err)
	}
	last := (*calls)[len(*calls)-1]
	if last.Path != "/computers/a1/runs/r1/questions/q1" || last.Body["answer"] != "blue" {
		t.Fatalf("reply call %+v", last)
	}
	if err := run.Wait(ctx, time.Millisecond); err != nil || run.Text() != "blue" {
		t.Fatalf("answer %q %v", run.Text(), err)
	}
}

func TestRunAsConversation(t *testing.T) {
	msgs := []any{
		map[string]any{"id": "r1:1", "run": "r1", "seq": 1, "from": "person", "type": "message", "text": "Book a table"},
		map[string]any{"id": "r1:4", "run": "r1", "seq": 4, "from": "agent", "type": "question", "text": "Which time?",
			"question": map[string]any{"id": "q1", "choices": []string{"7 pm", "8:30 pm"}, "state": "answered", "answer": "8:30 pm"}},
	}
	c, calls := stub(t, map[string]func(map[string]any, *http.Request) (int, any){
		"POST /computers":                    fixed(200, pcJSON),
		"POST /computers/a1/runs":            fixed(201, map[string]any{"id": "r2", "state": "waiting"}),
		"GET /computers/a1/runs/r2/messages": fixed(200, map[string]any{"run": map[string]any{"id": "r2"}, "messages": msgs[:1]}),
		"GET /computers/a1/runs/r2/conversation": fixed(200, map[string]any{
			"runs": []any{map[string]any{"id": "r1"}, map[string]any{"id": "r2"}}, "messages": msgs, "more": false}),
	})
	ctx := context.Background()
	pc, _ := c.Computer(ctx, "a1", nil)
	run, err := pc.Agent().Run(ctx, "Book a table", "")
	if err != nil {
		t.Fatal(err)
	}
	m, err := run.Messages(ctx)
	if err != nil || len(m) != 1 || m[0].From != "person" {
		t.Fatalf("messages: %v %+v", err, m)
	}
	convo, err := run.Conversation(ctx)
	if err != nil || len(convo.Runs) != 2 || convo.Messages[1].Question == nil || *convo.Messages[1].Question.Answer != "8:30 pm" {
		t.Fatalf("conversation: %v %+v", err, convo)
	}
	if last := (*calls)[len(*calls)-1]; last.Path != "/computers/a1/runs/r2/conversation" {
		t.Fatalf("last call %s", last.Path)
	}
}

func TestFilesAndRunsWithFiles(t *testing.T) {
	c, calls := stub(t, map[string]func(map[string]any, *http.Request) (int, any){
		"POST /computers":                     fixed(200, pcJSON),
		"PUT /computers/a1/files":             fixed(201, map[string]any{"path": "uploads/r.png", "size": 3}),
		"POST /computers/a1/runs":             fixed(201, map[string]any{"id": "r1", "state": "queued"}),
		"POST /computers/a1/runs/r1/messages": fixed(200, map[string]any{"id": "r1", "state": "running"}),
	})
	ctx := context.Background()
	pc, _ := c.Computer(ctx, "a1", nil)
	info, err := pc.Files().Upload(ctx, "uploads/r.png", []byte("png"))
	if err != nil || info.Size != 3 || (*calls)[1].Query != "path=uploads%2Fr.png" {
		t.Fatalf("upload: %v %+v %+v", err, info, (*calls)[1])
	}
	run, err := pc.Agent().RunWith(ctx, RunInput{Input: "What is this?", Files: []string{"uploads/r.png"}})
	if err != nil || (*calls)[2].Body["files"].([]any)[0] != "uploads/r.png" {
		t.Fatalf("run: %v %+v", err, (*calls)[2])
	}
	if err := run.MessageWith(ctx, "", []string{"uploads/b.png"}); err != nil || (*calls)[3].Body["files"].([]any)[0] != "uploads/b.png" {
		t.Fatalf("message: %v %+v", err, (*calls)[3])
	}
}
