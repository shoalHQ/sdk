// The Go side of testserver/drive.py: prints "ready", then "got <type> <n>" per event.
package main

import (
	"context"
	"fmt"
	"os"
	"sync"

	shoal "github.com/shoalHQ/sdk/go"
)

func main() {
	c, err := shoal.New(shoal.WithBaseURL(os.Getenv("SHOAL_TEST_STREAM_URL")))
	if err != nil {
		panic(err)
	}
	var once sync.Once
	s := c.Stream(context.Background(), shoal.StreamOptions{AgentID: "a1", OnConnect: func() { once.Do(func() { fmt.Println("ready") }) }})
	for s.Next() {
		e := s.Event()
		fmt.Println("got", e.Type, e.Data["n"])
	}
	fmt.Fprintln(os.Stderr, "stream ended:", s.Err())
}
