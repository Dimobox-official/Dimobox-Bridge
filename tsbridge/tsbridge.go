// Package tsbridge — встроенный userspace-Tailscale для Dimobox Bridge.
// VPN-слот не занимает: доступ к узлам tailnet идёт через локальные TCP-порты.
// Собственный трафик идёт обычными сокетами, поэтому, если Happ включён в режиме VPN, он проходит через Happ.
package tsbridge

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/netip"
	"os"
	"strconv"
	"strings"
	"sync"
	"time"

	"tailscale.com/net/netmon"
	"tailscale.com/net/socks5"
	"tailscale.com/tsnet"
)

var (
	mu       sync.Mutex
	srv      *tsnet.Server
	forwards = map[int]net.Listener{}
	starting bool

	socksLn   net.Listener
	socksPort int

	// Отдельный мьютекс: netmon вызывает getter изнутри tsnet.Start, пока Start держит mu.
	ifaceMu sync.Mutex
	ifaces  []netmon.Interface

	logMu   sync.Mutex
	logBuf  []string
)

// logf пишет в кольцевой буфер — его показывает экран «Журнал».
func logf(format string, args ...any) {
	line := time.Now().Format("15:04:05 ") + fmt.Sprintf(format, args...)
	logMu.Lock()
	logBuf = append(logBuf, line)
	if len(logBuf) > 300 {
		logBuf = logBuf[len(logBuf)-300:]
	}
	logMu.Unlock()
}

// Logs возвращает последние n строк журнала.
func Logs(n int) string {
	logMu.Lock()
	defer logMu.Unlock()
	if n > len(logBuf) {
		n = len(logBuf)
	}
	return strings.Join(logBuf[len(logBuf)-n:], "\n")
}

func init() {
	// В Android нет /etc/resolv.conf — резолвим через публичный DNS.
	net.DefaultResolver = &net.Resolver{PreferGo: true, Dial: func(ctx context.Context, _, _ string) (net.Conn, error) {
		var d net.Dialer
		return d.DialContext(ctx, "udp", "1.1.1.1:53")
	}}
	// Android 11+ запрещает netlink, поэтому список интерфейсов передаёт Kotlin.
	netmon.RegisterInterfaceGetter(func() ([]netmon.Interface, error) {
		ifaceMu.Lock()
		defer ifaceMu.Unlock()
		return ifaces, nil
	})
}

// SetInterfaces: строки "name|index|mtu|up|loopback|addr/prefix,addr/prefix".
func SetInterfaces(s string) {
	var out []netmon.Interface
	for _, line := range strings.Split(strings.TrimSpace(s), "\n") {
		f := strings.Split(line, "|")
		if len(f) < 6 {
			continue
		}
		idx, _ := strconv.Atoi(f[1])
		mtu, _ := strconv.Atoi(f[2])
		ni := &net.Interface{Name: f[0], Index: idx, MTU: mtu}
		if f[3] == "1" {
			ni.Flags |= net.FlagUp | net.FlagRunning
		}
		if f[4] == "1" {
			ni.Flags |= net.FlagLoopback
		}
		var addrs []net.Addr
		for _, a := range strings.Split(f[5], ",") {
			if p, err := netip.ParsePrefix(strings.TrimSpace(a)); err == nil {
				addrs = append(addrs, &net.IPNet{IP: p.Addr().AsSlice(), Mask: net.CIDRMask(p.Bits(), p.Addr().BitLen())})
			}
		}
		out = append(out, netmon.Interface{Interface: ni, AltAddrs: addrs})
	}
	ifaceMu.Lock()
	ifaces = out
	ifaceMu.Unlock()
}

// Start поднимает узел tailnet. authKey может быть пустым — тогда вход по ссылке из Status().
// tsnet.Start выполняется без mu, чтобы Status() не блокировался на время запуска.
func Start(dir, hostname, authKey string) error {
	mu.Lock()
	if srv != nil || starting {
		mu.Unlock()
		return nil
	}
	starting = true
	mu.Unlock()
	defer func() { mu.Lock(); starting = false; mu.Unlock() }()

	os.Setenv("TS_NO_LOGS_NO_SUPPORT", "true")
	os.Setenv("TS_LOGS_DIR", dir)
	s := &tsnet.Server{Dir: dir, Hostname: hostname, AuthKey: authKey, Logf: logf, UserLogf: logf}
	logf("start: dir=%s host=%s", dir, hostname)
	if err := s.Start(); err != nil {
		logf("start error: %v", err)
		return err
	}
	logf("start: ok")
	mu.Lock()
	srv = s
	mu.Unlock()
	return nil
}

func Stop() {
	mu.Lock()
	defer mu.Unlock()
	if socksLn != nil {
		socksLn.Close()
		socksLn, socksPort = nil, 0
	}
	for p, l := range forwards {
		l.Close()
		delete(forwards, p)
	}
	if srv != nil {
		srv.Close()
		srv = nil
	}
}

func Logout() error {
	mu.Lock()
	s := srv
	mu.Unlock()
	if s == nil {
		return errors.New("не запущен")
	}
	lc, err := s.LocalClient()
	if err != nil {
		return err
	}
	return lc.Logout(context.Background())
}

type peer struct {
	Name   string `json:"name"`
	IP     string `json:"ip"`
	OS     string `json:"os"`
	Online bool   `json:"online"`
}

// Status возвращает JSON: state, authURL, ip, peers, forwards.
func Status() string {
	mu.Lock()
	s := srv
	initial := "Stopped"
	sp := socksPort
	if starting {
		initial = "Starting"
	}
	var fw []int
	for p := range forwards {
		fw = append(fw, p)
	}
	mu.Unlock()
	res := map[string]any{"state": initial, "forwards": fw, "socks": sp}
	if s != nil {
		if lc, err := s.LocalClient(); err == nil {
			ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
			st, err := lc.Status(ctx)
			cancel()
			if err != nil {
				res["state"] = "Starting"
				res["error"] = err.Error()
			} else {
				res["state"] = st.BackendState
				res["authURL"] = st.AuthURL
				if len(st.TailscaleIPs) > 0 {
					res["ip"] = st.TailscaleIPs[0].String()
				}
				var peers []peer
				for _, p := range st.Peer {
					ip := ""
					if len(p.TailscaleIPs) > 0 {
						ip = p.TailscaleIPs[0].String()
					}
					name := strings.Split(p.DNSName, ".")[0]
					if name == "" {
						name = p.HostName
					}
					peers = append(peers, peer{name, ip, p.OS, p.Online})
				}
				res["peers"] = peers
			}
		}
	}
	b, _ := json.Marshal(res)
	return string(b)
}

// Forward слушает 127.0.0.1:localPort и пересылает соединения на target ("host:port") в tailnet.
func Forward(localPort int, target string) error {
	mu.Lock()
	defer mu.Unlock()
	if srv == nil {
		return errors.New("не запущен")
	}
	if l, ok := forwards[localPort]; ok {
		l.Close()
		delete(forwards, localPort)
	}
	l, err := net.Listen("tcp", fmt.Sprintf("127.0.0.1:%d", localPort))
	if err != nil {
		return err
	}
	forwards[localPort] = l
	logf("проброс 127.0.0.1:%d → %s", localPort, target)
	s := srv
	go func() {
		for {
			c, err := l.Accept()
			if err != nil {
				return
			}
			go pipe(s, c, target)
		}
	}()
	return nil
}

var (
	tsCGNAT = netip.MustParsePrefix("100.64.0.0/10")
	tsULA   = netip.MustParsePrefix("fd7a:115c:a1e0::/48")
)

// isTailnet: адрес tailnet, короткое имя устройства или *.ts.net.
func isTailnet(host string) bool {
	if ip, err := netip.ParseAddr(host); err == nil {
		return tsCGNAT.Contains(ip) || tsULA.Contains(ip)
	}
	return !strings.Contains(host, ".") || strings.HasSuffix(strings.TrimSuffix(host, "."), ".ts.net")
}

// StartSocks поднимает SOCKS5 на 127.0.0.1:port: tailnet — через Tailscale, остальное — обычными сокетами (то есть через Happ).
func StartSocks(port int) error {
	mu.Lock()
	defer mu.Unlock()
	if srv == nil {
		return errors.New("не запущен")
	}
	if socksLn != nil {
		socksLn.Close()
		socksLn, socksPort = nil, 0
	}
	ln, err := net.Listen("tcp", fmt.Sprintf("127.0.0.1:%d", port))
	if err != nil {
		return err
	}
	socksLn, socksPort = ln, port
	s := srv
	ss := &socks5.Server{
		Logf: func(string, ...any) {},
		Dialer: func(ctx context.Context, network, addr string) (net.Conn, error) {
			host, _, _ := net.SplitHostPort(addr)
			if isTailnet(host) {
				c, err := s.Dial(ctx, network, addr)
				if err != nil {
					logf("socks → %s: ошибка: %v", addr, err)
				}
				return c, err
			}
			var d net.Dialer
			return d.DialContext(ctx, network, addr)
		},
	}
	go ss.Serve(ln)
	logf("socks5 на 127.0.0.1:%d", port)
	return nil
}

func StopSocks() {
	mu.Lock()
	defer mu.Unlock()
	if socksLn != nil {
		socksLn.Close()
		socksLn, socksPort = nil, 0
	}
}

func ClearForwards() {
	mu.Lock()
	defer mu.Unlock()
	for p, l := range forwards {
		l.Close()
		delete(forwards, p)
	}
}

func pipe(s *tsnet.Server, c net.Conn, target string) {
	defer c.Close()
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	r, err := s.Dial(ctx, "tcp", target)
	cancel()
	if err != nil {
		logf("проброс → %s: ошибка: %v", target, err)
		return
	}
	logf("проброс → %s: подключено", target)
	defer r.Close()
	done := make(chan struct{}, 2)
	go func() { io.Copy(r, c); done <- struct{}{} }()
	go func() { io.Copy(c, r); done <- struct{}{} }()
	<-done
}
