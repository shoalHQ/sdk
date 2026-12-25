package shoal

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestBrowser(t *testing.T) {
	var acts []map[string]any
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		raw, _ := io.ReadAll(r.Body)
		body := map[string]any{}
		_ = json.Unmarshal(raw, &body)
		switch {
		case strings.HasSuffix(r.URL.Path, "/browser"):
			fmt.Fprint(w, `{"state":"running","tabs":1,"controller":"agent"}`)
		case strings.HasSuffix(r.URL.Path, "/browser/actions"):
			acts = append(acts, body)
			if body["action"] == "screenshot" {
				fmt.Fprintf(w, `{"format":"png","data":%q,"bytes":8}`, base64.StdEncoding.EncodeToString([]byte("PNG!")))
				return
			}
			if body["ref"] == "e9" {
				w.WriteHeader(409)
				fmt.Fprint(w, `{"error":{"code":"stale_ref","message":"ref e9 is gone","hint":"snapshot again"}}`)
				return
			}
			fmt.Fprint(w, `{"ok":true}`)
		case strings.HasSuffix(r.URL.Path, "/browser/live_view"):
			fmt.Fprintf(w, `{"url":"https://x/view","mode":%q}`, body["mode"])
		default:
			fmt.Fprint(w, `{"id":"cmp_1","agent_id":"a1"}`)
		}
	}))
	defer srv.Close()
	c, _ := New(WithAPIKey("sk_test"), WithBaseURL(srv.URL), WithMaxRetries(0))
	ctx := context.Background()
	pc, _ := c.Computer(ctx, "a1", nil)
	b := pc.Browser()
	if st, err := b.Status(ctx); err != nil || st.Controller != "agent" {
		t.Fatal(st, err)
	}
	if _, err := b.Goto(ctx, "https://example.com"); err != nil {
		t.Fatal(err)
	}
	if _, err := b.Type(ctx, "hello", map[string]any{"ref": "e3", "submit": true}); err != nil {
		t.Fatal(err)
	}
	if img, err := b.Screenshot(ctx, false); err != nil || string(img) != "PNG!" {
		t.Fatal(string(img), err)
	}
	if lv, err := b.LiveView(ctx, "control"); err != nil || lv.Mode != "control" {
		t.Fatal(lv, err)
	}
	if _, err := b.Click(ctx, map[string]any{"ref": "e9"}); err == nil || !strings.Contains(err.Error(), "gone") {
		t.Fatal("want the refusal", err)
	}
	if acts[0]["action"] != "navigate" || acts[0]["url"] != "https://example.com" || acts[1]["value"] != "hello" || acts[1]["submit"] != true {
		t.Fatal(acts)
	}
}
