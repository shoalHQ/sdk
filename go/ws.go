package shoal

// A small WebSocket client (RFC 6455), enough for live events: text messages, ping, pong and close.
// It keeps the module free of dependencies.

import (
	"bufio"
	"context"
	"crypto/rand"
	"crypto/sha1"
	"crypto/tls"
	"encoding/base64"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"time"
)

const wsMaxMessage = 4 << 20

type wsConn struct {
	conn net.Conn
	r    *bufio.Reader
	mu   sync.Mutex // one writer at a time
}

func dialWS(ctx context.Context, rawURL string) (*wsConn, error) {
	u, err := url.Parse(rawURL)
	if err != nil {
		return nil, err
	}
	secure := u.Scheme == "wss"
	if !secure && u.Scheme != "ws" {
		return nil, fmt.Errorf("not a WebSocket link: %s", u.Scheme)
	}
	host := u.Host
	if u.Port() == "" {
		if secure {
			host += ":443"
		} else {
			host += ":80"
		}
	}
	var d net.Dialer
	var conn net.Conn
	// Honour HTTPS_PROXY / HTTP_PROXY with a CONNECT tunnel, as net/http does.
	proxyScheme := "https"
	if !secure {
		proxyScheme = "http"
	}
	proxy, _ := http.ProxyFromEnvironment(&http.Request{URL: &url.URL{Scheme: proxyScheme, Host: u.Host}})
	if proxy != nil {
		if conn, err = d.DialContext(ctx, "tcp", proxy.Host); err != nil {
			return nil, err
		}
		fmt.Fprintf(conn, "CONNECT %s HTTP/1.1\r\nHost: %s\r\n\r\n", host, host)
		br := bufio.NewReader(conn)
		res, err := http.ReadResponse(br, &http.Request{Method: http.MethodConnect})
		if err != nil || res.StatusCode != 200 {
			conn.Close()
			return nil, fmt.Errorf("proxy refused the tunnel to %s", host)
		}
	} else if conn, err = d.DialContext(ctx, "tcp", host); err != nil {
		return nil, err
	}
	if secure {
		tc := tls.Client(conn, &tls.Config{ServerName: u.Hostname()})
		if err := tc.HandshakeContext(ctx); err != nil {
			conn.Close()
			return nil, err
		}
		conn = tc
	}
	if dl, ok := ctx.Deadline(); ok {
		conn.SetDeadline(dl)
	}
	keyBytes := make([]byte, 16)
	rand.Read(keyBytes)
	key := base64.StdEncoding.EncodeToString(keyBytes)
	path := u.RequestURI()
	fmt.Fprintf(conn, "GET %s HTTP/1.1\r\nHost: %s\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: %s\r\nSec-WebSocket-Version: 13\r\nUser-Agent: shoal-go/%s\r\n\r\n",
		path, u.Host, key, Version)
	br := bufio.NewReader(conn)
	res, err := http.ReadResponse(br, &http.Request{Method: http.MethodGet})
	if err != nil {
		conn.Close()
		return nil, err
	}
	if res.StatusCode != http.StatusSwitchingProtocols {
		body, _ := io.ReadAll(io.LimitReader(res.Body, 2048))
		conn.Close()
		return nil, fmt.Errorf("the server answered %d: %s", res.StatusCode, strings.TrimSpace(string(body)))
	}
	h := sha1.Sum([]byte(key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"))
	if res.Header.Get("Sec-WebSocket-Accept") != base64.StdEncoding.EncodeToString(h[:]) {
		conn.Close()
		return nil, errors.New("the server's WebSocket handshake didn't check out")
	}
	conn.SetDeadline(time.Time{})
	return &wsConn{conn: conn, r: br}, nil
}

func (w *wsConn) write(op byte, payload []byte) error {
	w.mu.Lock()
	defer w.mu.Unlock()
	head := []byte{0x80 | op}
	n := len(payload)
	switch {
	case n < 126:
		head = append(head, 0x80|byte(n))
	case n < 1<<16:
		head = append(head, 0x80|126, byte(n>>8), byte(n))
	default:
		head = append(head, 0x80|127)
		head = binary.BigEndian.AppendUint64(head, uint64(n))
	}
	mask := make([]byte, 4)
	rand.Read(mask)
	head = append(head, mask...)
	masked := make([]byte, n)
	for i := range payload {
		masked[i] = payload[i] ^ mask[i%4]
	}
	w.conn.SetWriteDeadline(time.Now().Add(15 * time.Second))
	_, err := w.conn.Write(append(head, masked...))
	return err
}

func (w *wsConn) sendText(s string) error { return w.write(0x1, []byte(s)) }

// readText answers pings, skips pongs, and returns the next whole text message; io.EOF once the server closes.
func (w *wsConn) readText(idle time.Duration) (string, error) {
	var msg []byte
	for {
		w.conn.SetReadDeadline(time.Now().Add(idle))
		var h [2]byte
		if _, err := io.ReadFull(w.r, h[:]); err != nil {
			return "", err
		}
		fin, op := h[0]&0x80 != 0, h[0]&0x0f
		n := uint64(h[1] & 0x7f)
		switch n {
		case 126:
			var b [2]byte
			if _, err := io.ReadFull(w.r, b[:]); err != nil {
				return "", err
			}
			n = uint64(binary.BigEndian.Uint16(b[:]))
		case 127:
			var b [8]byte
			if _, err := io.ReadFull(w.r, b[:]); err != nil {
				return "", err
			}
			n = binary.BigEndian.Uint64(b[:])
		}
		if n > wsMaxMessage || uint64(len(msg))+n > wsMaxMessage {
			return "", errors.New("message too large")
		}
		var mask []byte
		if h[1]&0x80 != 0 { // servers don't mask, but read it right if one does
			mask = make([]byte, 4)
			if _, err := io.ReadFull(w.r, mask); err != nil {
				return "", err
			}
		}
		payload := make([]byte, n)
		if _, err := io.ReadFull(w.r, payload); err != nil {
			return "", err
		}
		if mask != nil {
			for i := range payload {
				payload[i] ^= mask[i%4]
			}
		}
		switch op {
		case 0x8: // close: answer it, then report the end
			w.write(0x8, payload[:min(len(payload), 2)])
			return "", io.EOF
		case 0x9:
			w.write(0xA, payload)
			continue
		case 0xA:
			continue
		case 0x0, 0x1, 0x2:
			msg = append(msg, payload...)
			if fin {
				return string(msg), nil
			}
		}
	}
}

func (w *wsConn) close() {
	w.write(0x8, []byte{0x03, 0xe8}) // 1000
	w.conn.Close()
}
