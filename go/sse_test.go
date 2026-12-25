package shoal

import (
	"context"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestRunStream(t *testing.T) {
	calls := 0
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch {
		case strings.HasSuffix(r.URL.Path, "/events"):
			calls++
			if r.Header.Get("Accept") != "text/event-stream" {
				t.Errorf("accept %q", r.Header.Get("Accept"))
			}
			w.Header().Set("Content-Type", "text/event-stream")
			if calls == 1 {
				if r.URL.Query().Get("after") != "0" {
					t.Errorf("after %q", r.URL.Query().Get("after"))
				}
				fmt.Fprint(w, ": keep-alive\n\n")
				fmt.Fprint(w, "event: event\nid: 1\ndata: {\"seq\":1,\"kind\":\"input\"}\n\n")
				fmt.Fprint(w, "event: delta\r\ndata: {\"thread\":\"main\",\"text\":\"Hel\"}\r\n\r\n")
				fmt.Fprint(w, "event: delta\ndata: {\"thread\":\"main\",\"text\":\"lo\"}\n\n")
				fmt.Fprint(w, "event: end\ndata: {\"next\":3}\n\n") // the ten minutes ran out with the run still going
				return
			}
			if r.URL.Query().Get("after") != "3" {
				t.Errorf("resumed after %q", r.URL.Query().Get("after"))
			}
			fmt.Fprint(w, "event: event\ndata: {\"seq\":4,\"kind\":\"assistant\",\"text\":\"Hello\"}\n\n")
			fmt.Fprint(w, "event: event\ndata: {\"seq\":5,\"kind\":\"approval\",\"id\":\"ap1\"}\n\n: hold\n\n")
		case strings.HasSuffix(r.URL.Path, "/runs/r1"):
			state := "running"
			if calls > 1 {
				state = "approval"
			}
			fmt.Fprintf(w, `{"id":"r1","state":%q}`, state)
		default:
			fmt.Fprint(w, `{"id":"cmp_1","agent_id":"a1"}`)
		}
	}))
	defer srv.Close()
	c, _ := New(WithAPIKey("sk_test"), WithBaseURL(srv.URL), WithMaxRetries(0))
	ctx := context.Background()
	pc, err := c.Computer(ctx, "a1", nil)
	if err != nil {
		t.Fatal(err)
	}
	run, _ := pc.Agent().GetRun(ctx, "r1")
	var text strings.Builder
	var kinds []string
	err = run.Stream(ctx, 0, func(e StreamEvent) error {
		if e.Type == "text" {
			text.WriteString(e.Text)
		} else {
			kinds = append(kinds, e.Step["kind"].(string))
		}
		return nil
	})
	if err != nil {
		t.Fatal(err)
	}
	if text.String() != "Hello" || strings.Join(kinds, ",") != "input,assistant,approval" || run.State != "approval" || calls != 2 {
		t.Fatalf("text %q kinds %v state %s calls %d", text.String(), kinds, run.State, calls)
	}
}

func TestRunStreamRefused(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if strings.HasSuffix(r.URL.Path, "/events") {
			w.WriteHeader(429)
			fmt.Fprint(w, `{"error":{"code":"too_many_streams","message":"too many"}}`)
			return
		}
		fmt.Fprint(w, `{"id":"r1","state":"running"}`)
	}))
	defer srv.Close()
	c, _ := New(WithAPIKey("sk_test"), WithBaseURL(srv.URL), WithMaxRetries(0))
	pc, _ := c.Computer(context.Background(), "a1", nil)
	run, _ := pc.Agent().GetRun(context.Background(), "r1")
	if err := run.Stream(context.Background(), 0, func(StreamEvent) error { return nil }); err == nil {
		t.Fatal("want an error")
	}
}
