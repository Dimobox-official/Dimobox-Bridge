package tsbridge

import (
	"io"
	"net"
	"sync/atomic"
	"testing"
	"time"

	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/adapters/gonet"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv4"
)

type radminTestLink struct{ target atomic.Pointer[RadminStack] }

func (l *radminTestLink) SendPacket(packet []byte) {
	if target := l.target.Load(); target != nil {
		target.InjectPacket(packet)
	}
}

func TestRadminLoopbackForward(t *testing.T) {
	var toPeer, toClient radminTestLink
	client, err := NewRadminStack("26.0.0.23", &toPeer)
	if err != nil {
		t.Fatal(err)
	}
	defer client.Close()
	peer, err := NewRadminStack("26.0.0.24", &toClient)
	if err != nil {
		t.Fatal(err)
	}
	defer peer.Close()
	toPeer.target.Store(peer)
	toClient.target.Store(client)
	remote, err := gonet.ListenTCP(peer.stack, tcpip.FullAddress{NIC: radminNIC, Port: 5900}, ipv4.ProtocolNumber)
	if err != nil {
		t.Fatal(err)
	}
	defer remote.Close()

	available, err := net.ListenTCP("tcp4", &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	localAddr := available.Addr().(*net.TCPAddr)
	available.Close()
	if err := client.AddForward(localAddr.Port, "26.0.0.24:5900"); err != nil {
		t.Fatal(err)
	}
	received := make(chan string, 1)
	go func() {
		conn, err := remote.Accept()
		if err != nil {
			return
		}
		defer conn.Close()
		request, err := io.ReadAll(conn)
		if err == nil {
			received <- string(request)
			io.WriteString(conn, "reply")
		}
	}()
	conn, err := net.DialTCP("tcp4", nil, localAddr)
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	conn.SetDeadline(time.Now().Add(5 * time.Second))
	if _, err := io.WriteString(conn, "request"); err != nil {
		t.Fatal(err)
	}
	if err := conn.CloseWrite(); err != nil {
		t.Fatal(err)
	}
	if reply, err := io.ReadAll(conn); string(reply) != "reply" || err != nil {
		t.Fatalf("reply = %q, err = %v", reply, err)
	}
	if request := <-received; request != "request" {
		t.Fatalf("request = %q", request)
	}
	client.RemoveForward(localAddr.Port)
	if stale, err := net.DialTimeout("tcp4", localAddr.String(), time.Second); err == nil {
		stale.Close()
		t.Fatal("removed forward is still accepting connections")
	}
}
