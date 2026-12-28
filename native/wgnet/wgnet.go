// Package wgnet — WireGuard целиком внутри приложения (wireguard-go + сетевой стек gVisor).
//
// Каждый туннель — отдельное устройство со своим SOCKS5-прокси на 127.0.0.1.
// Системный VPN не нужен: туннелей может быть сколько угодно одновременно,
// и они не мешают OpenVPN или другому VPN-приложению на телефоне.
package wgnet

import (
	"bufio"
	"context"
	"encoding/base64"
	"encoding/binary"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"net"
	"net/netip"
	"strconv"
	"strings"
	"sync"
	"time"

	"golang.zx2c4.com/wireguard/conn"
	"golang.zx2c4.com/wireguard/device"
	"golang.zx2c4.com/wireguard/tun/netstack"
)

// Protector защищает UDP-сокет туннеля от захвата системным VPN (VpnService.protect).
type Protector interface {
	Protect(fd int) bool
}

var (
	protMu    sync.Mutex
	protector Protector
)

// SetProtector задаёт защиту сокетов (вызывается, когда работает OpenVPN приложения).
func SetProtector(p Protector) {
	protMu.Lock()
	protector = p
	protMu.Unlock()
}

// Tunnel — один поднятый WireGuard-туннель.
type Tunnel struct {
	dev  *device.Device
	bind conn.Bind
	tnet *netstack.Net
	ln   net.Listener
	logs *ring
	once sync.Once

	relMu  sync.Mutex
	relays []io.Closer
}

type ring struct {
	mu    sync.Mutex
	lines []string
}

func (r *ring) add(format string, args ...any) {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.lines = append(r.lines, time.Now().Format("15:04:05 ")+fmt.Sprintf(format, args...))
	if len(r.lines) > 40 {
		r.lines = r.lines[len(r.lines)-40:]
	}
}

func (r *ring) text() string {
	r.mu.Lock()
	defer r.mu.Unlock()
	return strings.Join(r.lines, "\n")
}

type config struct {
	ipc   string
	addrs []netip.Addr
	dns   []netip.Addr
	mtu   int
}

func keyHex(b64 string) (string, error) {
	raw, err := base64.StdEncoding.DecodeString(strings.TrimSpace(b64))
	if err != nil || len(raw) != 32 {
		return "", errors.New("неверный ключ WireGuard")
	}
	return hex.EncodeToString(raw), nil
}

func splitList(v string) []string {
	var out []string
	for _, p := range strings.Split(v, ",") {
		if p = strings.TrimSpace(p); p != "" {
			out = append(out, p)
		}
	}
	return out
}

type peerConf struct {
	pub, psk, endpoint string
	keepalive          int
	allowed            []string
}

// write выдаёт пира в формате UAPI: public_key обязан идти первым — всё до него считается настройкой устройства.
func (p *peerConf) write(b *strings.Builder) {
	fmt.Fprintf(b, "public_key=%s\nreplace_allowed_ips=true\n", p.pub)
	if p.psk != "" {
		fmt.Fprintf(b, "preshared_key=%s\n", p.psk)
	}
	if p.endpoint != "" {
		fmt.Fprintf(b, "endpoint=%s\n", p.endpoint)
	}
	if p.keepalive > 0 {
		fmt.Fprintf(b, "persistent_keepalive_interval=%d\n", p.keepalive)
	}
	for _, a := range p.allowed {
		fmt.Fprintf(b, "allowed_ip=%s\n", a)
	}
}

// parse разбирает конфиг в формате wg-quick (строки внутри разделов — в любом порядке).
func parse(text string) (*config, error) {
	c := &config{mtu: 1420}
	var privHex string
	var peers []*peerConf
	var cur *peerConf
	section := ""
	sc := bufio.NewScanner(strings.NewReader(text))
	for sc.Scan() {
		line := strings.TrimSpace(sc.Text())
		if i := strings.IndexAny(line, "#;"); i >= 0 {
			line = strings.TrimSpace(line[:i])
		}
		if line == "" {
			continue
		}
		if strings.HasPrefix(line, "[") {
			section = strings.ToLower(strings.Trim(line, "[] "))
			if section == "peer" {
				cur = &peerConf{}
				peers = append(peers, cur)
			}
			continue
		}
		k, v, ok := strings.Cut(line, "=")
		if !ok {
			continue
		}
		k = strings.ToLower(strings.TrimSpace(k))
		v = strings.TrimSpace(v)
		switch section {
		case "interface":
			switch k {
			case "privatekey":
				h, err := keyHex(v)
				if err != nil {
					return nil, err
				}
				privHex = h
			case "address":
				for _, a := range splitList(v) {
					if p, err := netip.ParsePrefix(a); err == nil {
						c.addrs = append(c.addrs, p.Addr())
					} else if addr, err := netip.ParseAddr(a); err == nil {
						c.addrs = append(c.addrs, addr)
					} else {
						return nil, fmt.Errorf("неверный Address: %s", a)
					}
				}
			case "dns":
				for _, a := range splitList(v) {
					if addr, err := netip.ParseAddr(a); err == nil {
						c.dns = append(c.dns, addr)
					}
				}
			case "mtu":
				if n, err := strconv.Atoi(v); err == nil && n >= 576 {
					c.mtu = n
				}
			}
		case "peer":
			switch k {
			case "publickey":
				h, err := keyHex(v)
				if err != nil {
					return nil, err
				}
				cur.pub = h
			case "presharedkey":
				h, err := keyHex(v)
				if err != nil {
					return nil, err
				}
				cur.psk = h
			case "endpoint":
				ap, err := netip.ParseAddrPort(v)
				if err != nil {
					ua, err2 := net.ResolveUDPAddr("udp", v)
					if err2 != nil {
						return nil, fmt.Errorf("не удалось найти адрес Endpoint %s", v)
					}
					ap = ua.AddrPort()
				}
				cur.endpoint = ap.String()
			case "allowedips":
				for _, a := range splitList(v) {
					if _, err := netip.ParsePrefix(a); err != nil {
						return nil, fmt.Errorf("неверный AllowedIPs: %s", a)
					}
					cur.allowed = append(cur.allowed, a)
				}
			case "persistentkeepalive":
				if n, err := strconv.Atoi(v); err == nil {
					cur.keepalive = n
				}
			}
		}
	}
	if privHex == "" {
		return nil, errors.New("в конфиге WireGuard нет PrivateKey")
	}
	if len(c.addrs) == 0 {
		return nil, errors.New("в конфиге WireGuard нет Address")
	}
	if len(peers) == 0 {
		return nil, errors.New("в конфиге WireGuard нет [Peer]")
	}
	var ipc strings.Builder
	fmt.Fprintf(&ipc, "private_key=%s\nreplace_peers=true\n", privHex)
	for _, p := range peers {
		if p.pub == "" {
			return nil, errors.New("в разделе [Peer] нет PublicKey")
		}
		p.write(&ipc)
	}
	c.ipc = ipc.String()
	return c, nil
}

// Start поднимает туннель и SOCKS5-прокси для него.
func Start(text string) (*Tunnel, error) {
	c, err := parse(text)
	if err != nil {
		return nil, err
	}
	tdev, tnet, err := netstack.CreateNetTUN(c.addrs, c.dns, c.mtu)
	if err != nil {
		return nil, fmt.Errorf("сетевой стек: %w", err)
	}
	logs := &ring{}
	logger := &device.Logger{
		Verbosef: func(format string, args ...any) {
			if !strings.HasPrefix(format, "Routine") && (strings.Contains(format, "andshake") || strings.Contains(format, "Keypair")) {
				logs.add(format, args...)
			}
		},
		Errorf: func(format string, args ...any) { logs.add("ошибка: "+format, args...) },
	}
	bind := conn.NewDefaultBind()
	dev := device.NewDevice(tdev, bind, logger)
	if err := dev.IpcSet(c.ipc); err != nil {
		dev.Close()
		return nil, fmt.Errorf("конфиг WireGuard: %w", err)
	}
	if err := dev.Up(); err != nil {
		dev.Close()
		return nil, fmt.Errorf("запуск WireGuard: %w", err)
	}
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		dev.Close()
		return nil, err
	}
	t := &Tunnel{dev: dev, bind: bind, tnet: tnet, ln: ln, logs: logs}
	t.protect()
	go t.serve()
	logs.add("туннель поднят, SOCKS на %s", ln.Addr())
	return t, nil
}

// protect отдаёт UDP-сокеты туннеля под защиту (если работает OpenVPN приложения).
func (t *Tunnel) protect() {
	protMu.Lock()
	p := protector
	protMu.Unlock()
	if p == nil {
		return
	}
	peek, ok := t.bind.(conn.PeekLookAtSocketFd)
	if !ok {
		return
	}
	if fd, err := peek.PeekLookAtSocketFd4(); err == nil && fd >= 0 {
		p.Protect(fd)
	}
	if fd, err := peek.PeekLookAtSocketFd6(); err == nil && fd >= 0 {
		p.Protect(fd)
	}
}

// Rebind пересоздаёт UDP-сокеты и защищает их заново (после запуска или остановки OpenVPN).
func (t *Tunnel) Rebind() {
	if err := t.dev.BindUpdate(); err != nil {
		t.logs.add("ошибка пересоздания сокетов: %v", err)
	}
	t.protect()
}

// Port — порт SOCKS5-прокси туннеля на 127.0.0.1.
func (t *Tunnel) Port() int {
	return t.ln.Addr().(*net.TCPAddr).Port
}

// Status — «последнее рукопожатие (unix, с) принято_байт отправлено_байт».
func (t *Tunnel) Status() string {
	s, err := t.dev.IpcGet()
	if err != nil {
		return "0 0 0"
	}
	var hs, rx, tx int64
	for _, line := range strings.Split(s, "\n") {
		k, v, ok := strings.Cut(line, "=")
		if !ok {
			continue
		}
		n, _ := strconv.ParseInt(v, 10, 64)
		switch k {
		case "last_handshake_time_sec":
			if n > hs {
				hs = n
			}
		case "rx_bytes":
			rx += n
		case "tx_bytes":
			tx += n
		}
	}
	return fmt.Sprintf("%d %d %d", hs, rx, tx)
}

// Log — последние события туннеля (для диагностики).
func (t *Tunnel) Log() string {
	return t.logs.text()
}

// RelayUDP открывает на 127.0.0.1 UDP-порт, датаграммы с которого уходят на host:port внутри туннеля,
// а ответы возвращаются последнему отправителю (для mosh). Возвращает локальный порт.
func (t *Tunnel) RelayUDP(host string, port int) (int, error) {
	addr, err := netip.ParseAddr(host)
	if err != nil {
		ips, lerr := t.tnet.LookupContextHost(context.Background(), host)
		if lerr != nil || len(ips) == 0 {
			return 0, fmt.Errorf("не удалось найти %s: %v", host, lerr)
		}
		if addr, err = netip.ParseAddr(ips[0]); err != nil {
			return 0, err
		}
	}
	remote, err := t.tnet.DialUDPAddrPort(netip.AddrPort{}, netip.AddrPortFrom(addr, uint16(port)))
	if err != nil {
		return 0, err
	}
	local, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		remote.Close()
		return 0, err
	}
	t.relMu.Lock()
	t.relays = append(t.relays, local, remote)
	t.relMu.Unlock()
	var mu sync.Mutex
	var peer *net.UDPAddr
	go func() {
		buf := make([]byte, 65535)
		for {
			n, from, err := local.ReadFromUDP(buf)
			if err != nil {
				remote.Close()
				return
			}
			mu.Lock()
			peer = from
			mu.Unlock()
			remote.Write(buf[:n])
		}
	}()
	go func() {
		buf := make([]byte, 65535)
		for {
			n, err := remote.Read(buf)
			if err != nil {
				local.Close()
				return
			}
			mu.Lock()
			p := peer
			mu.Unlock()
			if p != nil {
				local.WriteToUDP(buf[:n], p)
			}
		}
	}()
	t.logs.add("UDP-ретранслятор 127.0.0.1:%d → %s:%d", local.LocalAddr().(*net.UDPAddr).Port, addr, port)
	return local.LocalAddr().(*net.UDPAddr).Port, nil
}

// CloseRelays закрывает все UDP-ретрансляторы туннеля.
func (t *Tunnel) CloseRelays() {
	t.relMu.Lock()
	for _, c := range t.relays {
		c.Close()
	}
	t.relays = nil
	t.relMu.Unlock()
}

// Close останавливает туннель.
func (t *Tunnel) Close() {
	t.once.Do(func() {
		t.CloseRelays()
		t.ln.Close()
		t.dev.Close()
	})
}

// ---------- SOCKS5 (только CONNECT, без пароля, только 127.0.0.1) ----------

func (t *Tunnel) serve() {
	for {
		c, err := t.ln.Accept()
		if err != nil {
			return
		}
		go t.handle(c)
	}
}

func (t *Tunnel) handle(c net.Conn) {
	defer c.Close()
	_ = c.SetDeadline(time.Now().Add(30 * time.Second))
	hdr := make([]byte, 2)
	if _, err := io.ReadFull(c, hdr); err != nil || hdr[0] != 5 {
		return
	}
	methods := make([]byte, hdr[1])
	if _, err := io.ReadFull(c, methods); err != nil {
		return
	}
	if _, err := c.Write([]byte{5, 0}); err != nil {
		return
	}
	req := make([]byte, 4)
	if _, err := io.ReadFull(c, req); err != nil || req[1] != 1 {
		_, _ = c.Write([]byte{5, 7, 0, 1, 0, 0, 0, 0, 0, 0})
		return
	}
	var host string
	switch req[3] {
	case 1:
		b := make([]byte, 4)
		if _, err := io.ReadFull(c, b); err != nil {
			return
		}
		host = net.IP(b).String()
	case 4:
		b := make([]byte, 16)
		if _, err := io.ReadFull(c, b); err != nil {
			return
		}
		host = net.IP(b).String()
	case 3:
		l := make([]byte, 1)
		if _, err := io.ReadFull(c, l); err != nil {
			return
		}
		b := make([]byte, l[0])
		if _, err := io.ReadFull(c, b); err != nil {
			return
		}
		host = string(b)
	default:
		_, _ = c.Write([]byte{5, 8, 0, 1, 0, 0, 0, 0, 0, 0})
		return
	}
	pb := make([]byte, 2)
	if _, err := io.ReadFull(c, pb); err != nil {
		return
	}
	addr := net.JoinHostPort(host, strconv.Itoa(int(binary.BigEndian.Uint16(pb))))
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	remote, err := t.tnet.DialContext(ctx, "tcp", addr)
	cancel()
	if err != nil {
		t.logs.add("не удалось подключиться к %s: %v", addr, err)
		code := byte(5) // соединение отклонено
		if errors.Is(err, context.DeadlineExceeded) || strings.Contains(err.Error(), "timed out") {
			code = 4 // узел недоступен
		}
		_, _ = c.Write([]byte{5, code, 0, 1, 0, 0, 0, 0, 0, 0})
		return
	}
	defer remote.Close()
	if _, err := c.Write([]byte{5, 0, 0, 1, 0, 0, 0, 0, 0, 0}); err != nil {
		return
	}
	_ = c.SetDeadline(time.Time{})
	done := make(chan struct{}, 2)
	go func() { _, _ = io.Copy(remote, c); closeWrite(remote); done <- struct{}{} }()
	go func() { _, _ = io.Copy(c, remote); closeWrite(c); done <- struct{}{} }()
	<-done
	<-done
}

func closeWrite(c net.Conn) {
	if cw, ok := c.(interface{ CloseWrite() error }); ok {
		_ = cw.CloseWrite()
	}
}
