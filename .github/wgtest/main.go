// Тестовый сервер для автотеста на эмуляторе: WireGuard-пир (UDP 51900) и SSH внутри туннеля (10.9.0.1:22).
// Ключи — только для теста. SSH пускает пользователя test с паролем rackly и выполняет команды на машине CI.
package main

import (
	"crypto/ed25519"
	"crypto/rand"
	"encoding/base64"
	"encoding/binary"
	"encoding/hex"
	"fmt"
	"log"
	"net"
	"net/netip"
	"os/exec"

	"golang.org/x/crypto/ssh"
	"golang.zx2c4.com/wireguard/conn"
	"golang.zx2c4.com/wireguard/device"
	"golang.zx2c4.com/wireguard/tun/netstack"
)

const (
	serverPriv = "gDvpisL2swf1laAMGiz0rzJ0PNHbHUvggx3hdCAaLHY="
	clientPub  = "a22gTG1hhNlxrMbwG2c9euuXOJ6Y0fFp2aWtomh4kHc="
)

func hexKey(b64 string) string {
	b, err := base64.StdEncoding.DecodeString(b64)
	if err != nil {
		log.Fatal(err)
	}
	return hex.EncodeToString(b)
}

func main() {
	tdev, tnet, err := netstack.CreateNetTUN([]netip.Addr{netip.MustParseAddr("10.9.0.1")}, nil, 1420)
	if err != nil {
		log.Fatal(err)
	}
	dev := device.NewDevice(tdev, conn.NewDefaultBind(), device.NewLogger(device.LogLevelVerbose, "wg "))
	ipc := fmt.Sprintf("private_key=%s\nlisten_port=51900\npublic_key=%s\nallowed_ip=10.9.0.2/32\n", hexKey(serverPriv), hexKey(clientPub))
	if err := dev.IpcSet(ipc); err != nil {
		log.Fatal(err)
	}
	if err := dev.Up(); err != nil {
		log.Fatal(err)
	}

	_, hostPriv, _ := ed25519.GenerateKey(rand.Reader)
	signer, err := ssh.NewSignerFromKey(hostPriv)
	if err != nil {
		log.Fatal(err)
	}
	cfg := &ssh.ServerConfig{
		PasswordCallback: func(c ssh.ConnMetadata, pass []byte) (*ssh.Permissions, error) {
			if c.User() == "test" && string(pass) == "rackly" {
				return nil, nil
			}
			return nil, fmt.Errorf("denied")
		},
	}
	cfg.AddHostKey(signer)

	l, err := tnet.ListenTCP(&net.TCPAddr{IP: net.ParseIP("10.9.0.1"), Port: 22})
	if err != nil {
		log.Fatal(err)
	}
	log.Println("ready: WireGuard UDP 51900, SSH 10.9.0.1:22")
	for {
		c, err := l.Accept()
		if err != nil {
			log.Fatal(err)
		}
		go serve(c, cfg)
	}
}

func serve(c net.Conn, cfg *ssh.ServerConfig) {
	sc, chans, reqs, err := ssh.NewServerConn(c, cfg)
	if err != nil {
		log.Println("ssh handshake:", err)
		return
	}
	log.Println("ssh login:", sc.User(), "from", sc.RemoteAddr())
	go ssh.DiscardRequests(reqs)
	for nc := range chans {
		if nc.ChannelType() != "session" {
			_ = nc.Reject(ssh.UnknownChannelType, "only session")
			continue
		}
		ch, creqs, err := nc.Accept()
		if err != nil {
			continue
		}
		go func() {
			defer ch.Close()
			for r := range creqs {
				if r.Type != "exec" {
					_ = r.Reply(r.Type == "env" || r.Type == "pty-req", nil)
					continue
				}
				var p struct{ Cmd string }
				_ = ssh.Unmarshal(r.Payload, &p)
				_ = r.Reply(true, nil)
				log.Println("exec:", firstLine(p.Cmd))
				cmd := exec.Command("bash", "-c", p.Cmd)
				cmd.Stdout = ch
				cmd.Stderr = ch.Stderr()
				code := 0
				if err := cmd.Run(); err != nil {
					code = 1
					if ee, ok := err.(*exec.ExitError); ok {
						code = ee.ExitCode()
					}
				}
				st := make([]byte, 4)
				binary.BigEndian.PutUint32(st, uint32(code))
				_, _ = ch.SendRequest("exit-status", false, st)
				return
			}
		}()
	}
}

func firstLine(s string) string {
	for i, c := range s {
		if c == '\n' || i > 60 {
			return s[:i]
		}
	}
	return s
}
