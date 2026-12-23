package shoal

import (
	"crypto/hmac"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"strconv"
	"strings"
	"time"
)

// Event is a callback from Shoal: something happened on one of your agents' computers.
type Event struct {
	ID        string         `json:"id"`
	Type      string         `json:"type"`
	Org       string         `json:"org"`
	AgentID   *string        `json:"agent_id"`
	CreatedAt string         `json:"created_at"`
	Data      map[string]any `json:"data"`
}

// DefaultTolerance is how old a callback may be before VerifyCallback refuses it.
const DefaultTolerance = 5 * time.Minute

// VerifyCallback checks a callback really came from Shoal, then parses it. body is the raw request body (before
// any JSON parsing), signature the Shoal-Signature header and secret your callback signing secret (whsec_…) from
// Settings → Callback. Older calls than tolerance are refused (0 uses DefaultTolerance). Errors match ErrSignature.
func VerifyCallback(body []byte, signature, secret string, tolerance time.Duration) (*Event, error) {
	if signature == "" {
		return nil, sigErr("no Shoal-Signature header")
	}
	var t, v1 string
	for _, p := range strings.Split(signature, ",") {
		k, v, ok := strings.Cut(p, "=")
		if !ok {
			continue
		}
		switch strings.TrimSpace(k) {
		case "t":
			t = v
		case "v1":
			v1 = v
		}
	}
	ms, err := strconv.ParseInt(t, 10, 64)
	if err != nil || v1 == "" {
		return nil, sigErr("malformed Shoal-Signature header")
	}
	mac := hmac.New(sha256.New, []byte(secret))
	mac.Write([]byte(t + "."))
	mac.Write(body)
	got, err := hex.DecodeString(v1)
	if err != nil || !hmac.Equal(mac.Sum(nil), got) {
		return nil, sigErr("signature doesn't match; check you're using this organization's signing secret and the raw body")
	}
	if tolerance == 0 {
		tolerance = DefaultTolerance
	}
	if age := time.Since(time.UnixMilli(ms)); age > tolerance || age < -tolerance {
		return nil, sigErr("callback is too old")
	}
	var e Event
	if err := json.Unmarshal(body, &e); err != nil {
		return nil, sigErr("the body isn't JSON")
	}
	return &e, nil
}

type signatureError struct{ msg string }

func (e *signatureError) Error() string        { return "shoal: " + e.msg }
func (e *signatureError) Is(target error) bool { return target == ErrSignature }
func sigErr(m string) error                    { return &signatureError{m} }
