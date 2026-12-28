// rackly-mcp — MCP-сервер, через который Claude (приложение, коннектор) выполняет команды на ваших серверах.
package main

import (
	"bufio"
	"context"
	"encoding/json"
	"flag"
	"fmt"
	"log"
	"net/http"
	"os"
	"os/signal"
	"path/filepath"
	"strings"
	"syscall"
	"time"
)

var version = "dev"

const defaultConfigPath = "/etc/rackly-mcp/config.json"

func usage() {
	fmt.Fprint(os.Stderr, `rackly-mcp — коннектор Claude для ваших серверов

Команды:
  serve      запустить сервер (так его запускает systemd)
  pair       показать одноразовый код для подключения в Claude
  check      проверить конфиг и доступ к каждому серверу
  status     сколько клиентов подключено
  audit      последние команды из журнала (-n 30)
  revoke     отключить все подключения Claude (токены и клиенты)
  init       создать конфиг (-public-url https://…)
  version

Общий флаг: -config (по умолчанию /etc/rackly-mcp/config.json)
`)
}

func main() {
	log.SetFlags(0)
	if len(os.Args) < 2 {
		usage()
		os.Exit(2)
	}
	cmd := os.Args[1]
	fs := flag.NewFlagSet(cmd, flag.ExitOnError)
	cfgPath := fs.String("config", defaultConfigPath, "путь к config.json")
	n := fs.Int("n", 30, "сколько записей журнала показать")
	pub := fs.String("public-url", "", "публичный адрес, например https://mcp.example.com")
	_ = fs.Parse(os.Args[2:])

	switch cmd {
	case "version", "-v", "--version":
		fmt.Println("rackly-mcp", version)
	case "init":
		if err := initConfig(*cfgPath, *pub); err != nil {
			fatal(err)
		}
	case "serve":
		cfg := mustConfig(*cfgPath)
		log.SetFlags(log.LstdFlags)
		if err := serve(cfg); err != nil {
			fatal(err)
		}
	case "pair":
		cfg := mustConfig(*cfgPath)
		code, err := newPairCode(cfg.StateDir, time.Duration(cfg.PairCodeMinutes)*time.Minute)
		if err != nil {
			fatal(err)
		}
		fmt.Printf("\n  Код подключения:  %s\n\n  Действует %d минут, один раз. Адрес коннектора: %s/mcp\n\n", code, cfg.PairCodeMinutes, cfg.PublicURL)
	case "check":
		cfg := mustConfig(*cfgPath)
		fmt.Printf("public_url: %s/mcp\n", cfg.PublicURL)
		bad := 0
		for _, s := range cfg.Servers {
			r := run(context.Background(), cfg, s, "echo ok: $(hostname)", 20*time.Second)
			if r.Err == "" && r.Exit == 0 {
				fmt.Printf("  ✓ %-20s %s  [%s]\n", s.Name, strings.TrimSpace(r.Stdout), s.Mode)
			} else {
				bad++
				msg := r.Err
				if msg == "" {
					msg = fmt.Sprintf("код %d: %s", r.Exit, strings.TrimSpace(r.Stderr))
				}
				fmt.Printf("  ✗ %-20s %s\n", s.Name, msg)
			}
		}
		if len(cfg.Servers) == 0 {
			fmt.Println("  серверов нет — добавьте их в", *cfgPath)
		}
		if bad > 0 {
			os.Exit(1)
		}
	case "status":
		cfg := mustConfig(*cfgPath)
		st, err := openStore(cfg.StateDir)
		if err != nil {
			fatal(err)
		}
		c, a, r := st.summary()
		fmt.Printf("подключённых клиентов: %d (действующих токенов: доступ %d, обновление %d)\n", c, a, r)
	case "audit":
		cfg := mustConfig(*cfgPath)
		printAudit(filepath.Join(cfg.StateDir, "audit.log"), *n)
	case "revoke":
		cfg := mustConfig(*cfgPath)
		st, err := openStore(cfg.StateDir)
		if err != nil {
			fatal(err)
		}
		k, err := st.revokeAll()
		if err != nil {
			fatal(err)
		}
		fmt.Printf("Удалено токенов: %d. Claude придётся подключиться заново (rackly-mcp pair).\n", k)
	default:
		usage()
		os.Exit(2)
	}
}

func fatal(err error) {
	fmt.Fprintln(os.Stderr, "ошибка:", err)
	os.Exit(1)
}

func mustConfig(p string) *Config {
	c, err := loadConfig(p)
	if err != nil {
		fatal(err)
	}
	return c
}

func serve(cfg *Config) error {
	st, err := openStore(cfg.StateDir)
	if err != nil {
		return err
	}
	oauth := newOAuth(cfg, st)
	m := &MCP{cfg: cfg, oauth: oauth, audit: newAudit(cfg.StateDir)}
	mux := http.NewServeMux()
	guard := func(h http.HandlerFunc) http.HandlerFunc {
		return func(w http.ResponseWriter, r *http.Request) {
			if ip := clientIP(r, cfg); !cfg.ipAllowed(ip) {
				log.Printf("отказ: запрос %s %s с адреса %s (не в allow_cidrs)", r.Method, r.URL.Path, ip)
				http.Error(w, "forbidden", http.StatusForbidden)
				return
			}
			h(w, r)
		}
	}
	oauth.routes(mux, guard)
	mux.HandleFunc("/mcp", guard(m.handle))
	mux.HandleFunc("GET /{$}", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/plain; charset=utf-8")
		fmt.Fprintf(w, "rackly-mcp %s\nАдрес коннектора для Claude: %s/mcp\n", version, cfg.PublicURL)
	})
	srv := &http.Server{
		Addr:              cfg.Listen,
		Handler:           mux,
		ReadHeaderTimeout: 10 * time.Second,
		IdleTimeout:       120 * time.Second,
		MaxHeaderBytes:    64 << 10,
	}
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	go func() {
		<-ctx.Done()
		sctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		_ = srv.Shutdown(sctx)
	}()
	log.Printf("rackly-mcp %s слушает %s, коннектор: %s/mcp, серверов: %d", version, cfg.Listen, cfg.PublicURL, len(cfg.Servers))
	if err := srv.ListenAndServe(); err != nil && err != http.ErrServerClosed {
		return err
	}
	return nil
}

func initConfig(path, pub string) error {
	if _, err := os.Stat(path); err == nil {
		return fmt.Errorf("%s уже есть — правьте его, а не создавайте заново", path)
	}
	if pub == "" {
		return fmt.Errorf("укажите -public-url https://ваш-домен")
	}
	host, _ := os.Hostname()
	if host == "" {
		host = "local"
	}
	c := defaultConfig()
	c.PublicURL = strings.TrimRight(pub, "/")
	c.Servers = []ServerConf{{Name: host, Description: "сервер, где установлен rackly-mcp", Local: true, Mode: "readonly"}}
	if err := c.validate(); err != nil {
		return err
	}
	b, _ := json.MarshalIndent(c, "", "  ")
	if err := os.MkdirAll(filepath.Dir(path), 0o700); err != nil {
		return err
	}
	if err := os.WriteFile(path, append(b, '\n'), 0o600); err != nil {
		return err
	}
	fmt.Println("Создан", path)
	return nil
}

func printAudit(path string, n int) {
	f, err := os.Open(path)
	if err != nil {
		fmt.Println("журнал пуст")
		return
	}
	defer f.Close()
	var lines []string
	sc := bufio.NewScanner(f)
	sc.Buffer(make([]byte, 1<<20), 1<<20)
	for sc.Scan() {
		lines = append(lines, sc.Text())
		if len(lines) > n {
			lines = lines[1:]
		}
	}
	for _, l := range lines {
		var r map[string]string
		if json.Unmarshal([]byte(l), &r) != nil {
			continue
		}
		fmt.Printf("%s  %-13s %-12s %s  → %s\n", r["time"], r["tool"], r["server"], r["command"], r["result"])
	}
}
