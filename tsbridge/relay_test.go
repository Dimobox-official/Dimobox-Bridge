package tsbridge

import (
	"bytes"
	"fmt"
	"io"
	"net"
	"testing"
	"time"

	"tailscale.com/tsnet"
)

func tcpPair(t *testing.T) (*net.TCPConn, *net.TCPConn) {
	t.Helper()
	l, err := net.ListenTCP("tcp4", &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer l.Close()
	a, err := net.DialTCP("tcp4", nil, l.Addr().(*net.TCPAddr))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { a.Close() })
	b, err := l.AcceptTCP()
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { b.Close() })
	for _, c := range []*net.TCPConn{a, b} {
		c.SetDeadline(time.Now().Add(10 * time.Second))
	}
	return a, b
}

// Wrap the far side like a userspace TCP connection, without TCPConn's
// optimized ReadFrom and WriteTo implementations.
type testPeer struct{ net.Conn }

func (c testPeer) CloseWrite() error { return c.Conn.(*net.TCPConn).CloseWrite() }

func TestRelayReplyAfterFIN(t *testing.T) {
	client, local := tcpPair(t)
	remote, peer := tcpPair(t)
	done := make(chan struct{})
	go func() {
		defer close(done)
		relayTCP(local, testPeer{remote})
	}()
	send := func(from, to *net.TCPConn, data []byte) {
		t.Helper()
		result := make(chan error, 1)
		go func() {
			_, err := from.Write(data)
			if err == nil {
				err = from.CloseWrite()
			}
			result <- err
		}()
		got, err := io.ReadAll(to)
		if err != nil || !bytes.Equal(got, data) {
			t.Fatalf("received %d of %d bytes: %v", len(got), len(data), err)
		}
		if err := <-result; err != nil {
			t.Fatal(err)
		}
	}
	send(client, peer, bytes.Repeat([]byte("request"), 100_000))
	send(peer, client, bytes.Repeat([]byte("reply"), 200_000))
	select {
	case <-done:
	case <-time.After(2 * time.Second):
		t.Fatal("relay did not finish")
	}
}

func TestConfigurePortsKeepsListeners(t *testing.T) {
	// No network login or dial. The test only opens local listeners.
	srv = &tsnet.Server{}
	t.Cleanup(func() {
		ConfigurePorts("{}", 0)
		srv = nil
	})
	freePort := func() int {
		ln, err := net.Listen("tcp4", "127.0.0.1:0")
		if err != nil {
			t.Fatal(err)
		}
		defer ln.Close()
		return ln.Addr().(*net.TCPAddr).Port
	}
	socks := freePort()
	if err := ConfigurePorts("{}", socks); err != nil {
		t.Fatal(err)
	}
	originalSocks := socksLn
	p := freePort()
	first := fmt.Sprintf(`{"%d":"one:5900"}`, p)
	if err := ConfigurePorts(first, socks); err != nil {
		t.Fatal(err)
	}
	original := forwards[p].Listener
	q := freePort()
	both := fmt.Sprintf(`{"%d":"one:5900","%d":"two:22"}`, p, q)
	if err := ConfigurePorts(both, socks); err != nil {
		t.Fatal(err)
	}
	if forwards[p].Listener != original || forwards[q].Listener == nil || socksLn != originalSocks {
		t.Fatal("adding a port replaced another listener")
	}
	if err := ConfigurePorts(first, 0); err != nil {
		t.Fatal(err)
	}
	if len(forwards) != 1 || forwards[p].Listener != original || socksLn != nil {
		t.Fatal("incorrect listeners after removing a port and SOCKS")
	}
	if err := ConfigurePorts(fmt.Sprintf(`{"%d":"three:22"}`, p), 0); err != nil {
		t.Fatal(err)
	}
	if forwards[p].Listener == original || forwards[p].target != "three:22" {
		t.Fatal("changed target was not applied")
	}
}

// Isolate buffer allocation for a userspace stream. This is not a WAN speed test.
func BenchmarkStreamCopy(b *testing.B) {
	payload := bytes.Repeat([]byte{123}, 256*1024)
	for _, name := range []string{"original", "pooled"} {
		b.Run(name, func(b *testing.B) {
			b.ReportAllocs()
			b.SetBytes(int64(len(payload)))
			var source bytes.Reader
			var sink bytes.Buffer
			sink.Grow(len(payload))
			reader, writer := struct{ io.Reader }{&source}, struct{ io.Writer }{&sink}
			for b.Loop() {
				source.Reset(payload)
				sink.Reset()
				if name == "original" {
					io.Copy(writer, reader)
				} else {
					copyStream(writer, reader)
				}
				if sink.Len() != len(payload) {
					b.Fatal("short copy")
				}
			}
		})
	}
}
