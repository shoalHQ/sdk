package shoal

import (
	"bufio"
	"encoding/binary"
	"io"
	"net"
	"strings"
	"testing"
	"time"
)

// frame builds an unmasked server frame.
func frame(fin bool, op byte, payload []byte) []byte {
	b0 := op
	if fin {
		b0 |= 0x80
	}
	out := []byte{b0}
	n := len(payload)
	switch {
	case n < 126:
		out = append(out, byte(n))
	case n < 1<<16:
		out = append(out, 126, byte(n>>8), byte(n))
	default:
		out = append(out, 127)
		out = binary.BigEndian.AppendUint64(out, uint64(n))
	}
	return append(out, payload...)
}

func TestWSFrames(t *testing.T) {
	client, server := net.Pipe()
	w := &wsConn{conn: client, r: bufio.NewReader(client)}
	mid, big := strings.Repeat("m", 200), strings.Repeat("b", 70000)
	got := make(chan []byte, 1)
	go func() {
		server.Write(frame(true, 0x9, []byte("hi")))   // a ping first: answered with a pong
		hdr := make([]byte, 2+4+2)                       // the client's masked pong of "hi"
		io.ReadFull(server, hdr)
		got <- hdr
		server.Write(frame(true, 0x1, []byte(mid)))
		server.Write(frame(true, 0x1, []byte(big)))
		server.Write(frame(false, 0x1, []byte("frag")))
		server.Write(frame(true, 0x0, []byte("ment")))
		server.Write(frame(true, 0x8, []byte{0x03, 0xf4}))
		io.Copy(io.Discard, server)
	}()
	for _, want := range []string{mid, big, "fragment"} {
		s, err := w.readText(5 * time.Second)
		if err != nil || s != want {
			t.Fatalf("read %d bytes, err %v; wanted %d bytes", len(s), err, len(want))
		}
	}
	if hdr := <-got; hdr[0] != 0x8A || hdr[1] != 0x82 {
		t.Fatalf("pong frame header %x", hdr[:2])
	}
	if _, err := w.readText(time.Second); err != io.EOF {
		t.Fatalf("close: %v", err)
	}
}
