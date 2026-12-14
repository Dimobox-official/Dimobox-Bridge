package tsbridge

import (
	"context"
	"fmt"
	"io"
	"net"
	"net/netip"
	"strconv"
	"sync"
	"time"

	"gvisor.dev/gvisor/pkg/buffer"
	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/adapters/gonet"
	"gvisor.dev/gvisor/pkg/tcpip/link/channel"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv4"
	"gvisor.dev/gvisor/pkg/tcpip/stack"
	"gvisor.dev/gvisor/pkg/tcpip/transport/tcp"
)

var radminNetwork = netip.MustParsePrefix("26.0.0.0/8")

const radminNIC tcpip.NICID = 1

// RadminPacketOutput sends a complete IPv4 packet to the embedded OpenRad engine.
type RadminPacketOutput interface {
	SendPacket(packet []byte)
}

type radminForward struct {
	listener net.Listener
	cancel   context.CancelFunc
}

// RadminStack terminates TCP over the OpenRad packet link in userspace.
type RadminStack struct {
	mu       sync.Mutex
	ctx      context.Context
	cancel   context.CancelFunc
	stack    *stack.Stack
	link     *channel.Endpoint
	vip      netip.Addr
	forwards map[int]radminForward
}

func NewRadminStack(vip string, output RadminPacketOutput) (*RadminStack, error) {
	addr, err := netip.ParseAddr(vip)
	if err != nil || !radminNetwork.Contains(addr) || output == nil {
		return nil, fmt.Errorf("invalid Radmin VPN interface address")
	}
	ip := stack.New(stack.Options{
		NetworkProtocols:   []stack.NetworkProtocolFactory{ipv4.NewProtocol},
		TransportProtocols: []stack.TransportProtocolFactory{tcp.NewProtocol},
	})
	link := channel.New(128, 1500, "")
	address := tcpip.ProtocolAddress{
		Protocol: ipv4.ProtocolNumber,
		AddressWithPrefix: tcpip.AddressWithPrefix{
			Address: tcpip.AddrFrom4(addr.As4()), PrefixLen: radminNetwork.Bits(),
		},
	}
	if err := ip.CreateNIC(radminNIC, link); err != nil {
		link.Close()
		ip.Close()
		return nil, fmt.Errorf("Radmin NIC: %s", err)
	}
	if err := ip.AddProtocolAddress(radminNIC, address, stack.AddressProperties{}); err != nil {
		link.Close()
		ip.Close()
		return nil, fmt.Errorf("Radmin address: %s", err)
	}
	ip.SetRouteTable([]tcpip.Route{{Destination: address.AddressWithPrefix.Subnet(), NIC: radminNIC}})
	ctx, cancel := context.WithCancel(context.Background())
	r := &RadminStack{ctx: ctx, cancel: cancel, stack: ip, link: link, vip: addr,
		forwards: make(map[int]radminForward)}
	go r.sendPackets(output)
	return r, nil
}

func (r *RadminStack) sendPackets(output RadminPacketOutput) {
	for r.ctx.Err() == nil {
		packet := r.link.ReadContext(r.ctx)
		if packet == nil {
			return
		}
		view := packet.ToView()
		packet.DecRef()
		if r.ctx.Err() == nil {
			output.SendPacket(view.AsSlice())
		}
		view.Release()
	}
}

func (r *RadminStack) InjectPacket(data []byte) {
	if r.ctx.Err() != nil || len(data) < 20 || len(data) > 1500 || data[0]>>4 != 4 {
		return
	}
	packet := stack.NewPacketBuffer(stack.PacketBufferOptions{Payload: buffer.MakeWithData(data)})
	defer packet.DecRef()
	r.link.InjectInbound(ipv4.ProtocolNumber, packet)
}

// AddForward exposes a single Radmin TCP endpoint on Android loopback.
func (r *RadminStack) AddForward(localPort int, target string) error {
	addr, err := netip.ParseAddrPort(target)
	if err != nil || !radminNetwork.Contains(addr.Addr()) || addr.Addr() == r.vip || addr.Port() == 0 {
		return fmt.Errorf("укажите адрес другого узла 26.x.x.x и TCP-порт")
	}
	if localPort < 1024 || localPort > 65535 {
		return fmt.Errorf("локальный порт должен быть от 1024 до 65535")
	}
	r.mu.Lock()
	defer r.mu.Unlock()
	if r.ctx.Err() != nil {
		return fmt.Errorf("Radmin VPN отключён")
	}
	if _, ok := r.forwards[localPort]; ok {
		return fmt.Errorf("локальный порт уже настроен")
	}
	listener, err := net.Listen("tcp4", net.JoinHostPort("127.0.0.1", strconv.Itoa(localPort)))
	if err != nil {
		return err
	}
	ctx, cancel := context.WithCancel(r.ctx)
	r.forwards[localPort] = radminForward{listener, cancel}
	remote := tcpip.FullAddress{NIC: radminNIC, Addr: tcpip.AddrFrom4(addr.Addr().As4()), Port: addr.Port()}
	go func() {
		for {
			client, err := listener.Accept()
			if err != nil {
				return
			}
			go r.pipe(ctx, client, remote)
		}
	}()
	return nil
}

func (r *RadminStack) pipe(ctx context.Context, client net.Conn, remote tcpip.FullAddress) {
	defer client.Close()
	stopClient := context.AfterFunc(ctx, func() { client.Close() })
	defer stopClient()
	dialCtx, cancel := context.WithTimeout(ctx, 20*time.Second)
	dest, err := gonet.DialContextTCP(dialCtx, r.stack, remote, ipv4.ProtocolNumber)
	cancel()
	if err != nil {
		return
	}
	defer dest.Close()
	stopDest := context.AfterFunc(ctx, func() { dest.Close() })
	defer stopDest()
	done := make(chan struct{})
	go func() {
		defer close(done)
		if _, err := io.Copy(dest, client); err != nil {
			dest.Close()
		} else {
			dest.CloseWrite()
		}
	}()
	if _, err := io.Copy(client, dest); err != nil {
		client.Close()
	} else {
		client.(*net.TCPConn).CloseWrite()
	}
	<-done
}

func (r *RadminStack) RemoveForward(localPort int) {
	r.mu.Lock()
	defer r.mu.Unlock()
	if forward, ok := r.forwards[localPort]; ok {
		forward.cancel()
		forward.listener.Close()
		delete(r.forwards, localPort)
	}
}

func (r *RadminStack) Close() {
	r.mu.Lock()
	defer r.mu.Unlock()
	if r.ctx.Err() != nil {
		return
	}
	r.cancel()
	for _, forward := range r.forwards {
		forward.listener.Close()
	}
	clear(r.forwards)
	r.link.Close()
	r.stack.Close()
}
