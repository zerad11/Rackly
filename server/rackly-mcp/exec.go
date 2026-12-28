package main

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"syscall"
	"time"
)

type Result struct {
	Server   string
	Command  string
	Exit     int
	Duration time.Duration
	Stdout   string
	Stderr   string
	Err      string // не удалось запустить, таймаут и т. п.
}

// headTail хранит начало и конец вывода, чтобы гигантский лог не съел память.
type headTail struct {
	max   int
	head  []byte
	tail  []byte
	total int
}

func (h *headTail) Write(p []byte) (int, error) {
	n0 := len(p)
	h.total += n0
	half := h.max / 2
	if len(h.head) < half {
		n := half - len(h.head)
		if n > len(p) {
			n = len(p)
		}
		h.head = append(h.head, p[:n]...)
		p = p[n:]
	}
	if len(p) > 0 {
		h.tail = append(h.tail, p...)
		if len(h.tail) > half {
			h.tail = h.tail[len(h.tail)-half:]
		}
	}
	return n0, nil
}

func (h *headTail) String() string {
	if h.total <= len(h.head)+len(h.tail) {
		return string(h.head) + string(h.tail)
	}
	skipped := h.total - len(h.head) - len(h.tail)
	return string(h.head) + fmt.Sprintf("\n… [пропущено %d байт] …\n", skipped) + string(h.tail)
}

func run(ctx context.Context, cfg *Config, s ServerConf, command string, timeout time.Duration) Result {
	res := Result{Server: s.Name, Command: command, Exit: -1}
	ctx, cancel := context.WithTimeout(ctx, timeout)
	defer cancel()
	var cmd *exec.Cmd
	if s.Local {
		cmd = exec.CommandContext(ctx, "bash", "-c", command)
	} else {
		args := []string{
			"-T", "-o", "BatchMode=yes", "-o", "ConnectTimeout=10",
			"-o", "StrictHostKeyChecking=accept-new",
			"-o", "UserKnownHostsFile=" + filepath.Join(cfg.StateDir, "known_hosts"),
			"-o", "ServerAliveInterval=15", "-o", "ServerAliveCountMax=2",
		}
		if s.Key != "" {
			args = append(args, "-i", s.Key, "-o", "IdentitiesOnly=yes")
		}
		if s.Port != 0 {
			args = append(args, "-p", strconv.Itoa(s.Port))
		}
		args = append(args, "--", s.SSH, command)
		cmd = exec.CommandContext(ctx, "ssh", args...)
	}
	cmd.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}
	cmd.Cancel = func() error { return syscall.Kill(-cmd.Process.Pid, syscall.SIGKILL) }
	cmd.WaitDelay = 3 * time.Second
	out := &headTail{max: cfg.MaxOutput}
	errb := &headTail{max: cfg.MaxOutput / 3}
	cmd.Stdout, cmd.Stderr = out, errb
	start := time.Now()
	err := cmd.Run()
	res.Duration = time.Since(start)
	res.Stdout, res.Stderr = out.String(), errb.String()
	var ee *exec.ExitError
	switch {
	case ctx.Err() == context.DeadlineExceeded:
		res.Err = fmt.Sprintf("прервано по таймауту (%d с)", int(timeout.Seconds()))
	case ctx.Err() != nil:
		res.Err = "отменено"
	case errors.As(err, &ee):
		res.Exit = ee.ExitCode()
	case err != nil:
		res.Err = err.Error()
	default:
		res.Exit = 0
	}
	if !s.Local && res.Exit == 255 && res.Err == "" {
		res.Err = "ssh не смог подключиться (код 255): проверьте адрес, ключ и что публичный ключ rackly-mcp добавлен на сервер"
	}
	return res
}

func (r Result) Text() string {
	var b strings.Builder
	fmt.Fprintf(&b, "[%s] $ %s\n", r.Server, r.Command)
	if r.Err != "" {
		fmt.Fprintf(&b, "ошибка: %s\n", r.Err)
	} else {
		fmt.Fprintf(&b, "код выхода %d, %.1f с\n", r.Exit, r.Duration.Seconds())
	}
	if s := strings.TrimRight(r.Stdout, "\n"); s != "" {
		b.WriteString(s)
		b.WriteString("\n")
	}
	if s := strings.TrimRight(r.Stderr, "\n"); s != "" {
		b.WriteString("--- stderr ---\n")
		b.WriteString(s)
		b.WriteString("\n")
	}
	return b.String()
}

// ---- Читающие команды ----
//
// run_readonly пропускает только конвейер из известных команд без перенаправлений и подстановок.
// Проверка намеренно строгая: если сомневается — отказывает, и тогда Claude использует run_command
// (а вы подтверждаете его в приложении).

type argRule func(args []string) error

func noFlags(bad ...string) argRule {
	return func(args []string) error {
		for _, a := range args {
			for _, b := range bad {
				if a == b || (strings.HasPrefix(b, "--") && strings.HasPrefix(a, b+"=")) {
					return fmt.Errorf("флаг %s не разрешён в режиме чтения", a)
				}
				// склеенные короткие флаги: -fn → -f
				if len(b) == 2 && b[0] == '-' && len(a) > 2 && a[0] == '-' && a[1] != '-' && strings.ContainsRune(a[1:], rune(b[1])) && !strings.ContainsAny(a, "=/") {
					return fmt.Errorf("флаг %s не разрешён в режиме чтения", b)
				}
			}
		}
		return nil
	}
}

func needFlag(any ...string) argRule {
	return func(args []string) error {
		for _, a := range args {
			for _, f := range any {
				if a == f || strings.HasPrefix(a, f) {
					return nil
				}
			}
		}
		return fmt.Errorf("нужен флаг %s (иначе команда не завершится)", any[0])
	}
}

// firstWord — первое слово, не начинающееся с «-».
func firstWord(args []string) string {
	for _, a := range args {
		if !strings.HasPrefix(a, "-") {
			return a
		}
	}
	return ""
}

func subcommands(allowed ...string) argRule {
	return func(args []string) error {
		w := firstWord(args)
		if w == "" {
			return nil
		}
		for _, a := range allowed {
			if w == a {
				return nil
			}
		}
		return fmt.Errorf("подкоманда %q не разрешена в режиме чтения (можно: %s)", w, strings.Join(allowed, ", "))
	}
}

func all(rules ...argRule) argRule {
	return func(args []string) error {
		for _, r := range rules {
			if err := r(args); err != nil {
				return err
			}
		}
		return nil
	}
}

func noWords(words ...string) argRule {
	return func(args []string) error {
		for _, a := range args {
			for _, w := range words {
				if strings.EqualFold(a, w) {
					return fmt.Errorf("%q не разрешено в режиме чтения", a)
				}
			}
		}
		return nil
	}
}

func noArgs(args []string) error {
	if len(args) > 0 {
		return errors.New("в режиме чтения — только без аргументов")
	}
	return nil
}

var anyArgs argRule = func([]string) error { return nil }

var readonlyRules = map[string]argRule{
	"uptime": anyArgs, "free": anyArgs, "df": anyArgs, "du": anyArgs, "lsblk": anyArgs, "ls": anyArgs,
	"cat": anyArgs, "head": anyArgs, "grep": anyArgs, "egrep": anyArgs, "fgrep": anyArgs, "zgrep": anyArgs,
	"zcat": anyArgs, "wc": anyArgs, "sort": noFlags("-o", "--output"), "uniq": anyArgs, "cut": anyArgs, "tr": anyArgs,
	"column": anyArgs, "nl": anyArgs, "ps": anyArgs, "pgrep": anyArgs, "pidof": anyArgs, "vmstat": anyArgs,
	"iostat": anyArgs, "mpstat": anyArgs, "uname": anyArgs, "hostname": noArgs, "whoami": anyArgs, "id": anyArgs,
	"date": noFlags("-s", "--set"), "who": anyArgs, "w": anyArgs, "last": anyArgs, "lscpu": anyArgs, "lsmem": anyArgs,
	"lspci": anyArgs, "lsusb": anyArgs, "nproc": anyArgs, "stat": anyArgs, "file": anyArgs, "findmnt": anyArgs,
	"sensors": anyArgs, "getent": anyArgs, "dig": anyArgs, "nslookup": anyArgs, "host": anyArgs, "ss": noFlags("-K", "--kill"),
	"netstat": anyArgs, "readlink": anyArgs, "realpath": anyArgs, "basename": anyArgs, "dirname": anyArgs,
	"md5sum": anyArgs, "sha256sum": anyArgs, "jq": anyArgs, "echo": anyArgs, "true": anyArgs,
	"tail":        noFlags("-f", "-F", "--follow", "--retry"),
	"top":         topRule,
	"ping":        needFlag("-c"),
	"mount":       noArgs,
	"hostnamectl": subcommands("status"),
	"timedatectl": subcommands("status", "show", "timesync-status", "show-timesync", "list-timezones"),
	"dmesg":       noFlags("-c", "-C", "--clear", "-D", "--console-off", "-E", "--console-on", "-n", "--console-level", "-w", "--follow", "-W", "--follow-new"),
	"journalctl": noFlags("-f", "--follow", "--rotate", "--flush", "--sync", "--relinquish-var", "--smart-relinquish-var",
		"--vacuum-size", "--vacuum-time", "--vacuum-files", "--setup-keys", "--update-catalog"),
	"systemctl": subcommands("status", "show", "list-units", "list-unit-files", "list-timers", "list-sockets",
		"list-dependencies", "list-jobs", "is-active", "is-enabled", "is-failed", "is-system-running", "cat", "get-default"),
	"ip": all(noWords("add", "del", "delete", "set", "flush", "change", "replace", "append", "prepend", "save", "restore", "exec", "attach", "detach")),
	"docker": all(subcommands("ps", "logs", "inspect", "images", "stats", "top", "version", "info", "port", "network", "volume", "image", "container", "compose", "system", "context"),
		noFlags("-f", "--follow"), noWords("rm", "prune", "create", "connect", "disconnect", "kill", "stop", "start", "restart", "exec", "run", "up", "down", "pull", "push", "build", "update", "rename", "pause", "unpause", "commit", "cp", "attach", "use", "import", "load", "save", "tag", "events"),
		statsNoStream),
	"kubectl": all(subcommands("get", "describe", "logs", "top", "explain", "version", "api-resources", "api-versions", "cluster-info", "events", "auth", "config"),
		noFlags("-f", "--follow", "-w", "--watch", "--watch-only", "--raw"),
		noSecrets, noWords("set-context", "use-context", "set-cluster", "set-credentials", "delete-context", "delete-cluster", "unset", "set", "rename-context", "reconcile")),
	"crictl":    subcommands("ps", "pods", "images", "inspect", "inspectp", "stats", "info", "version"),
	"apt":       subcommands("list", "policy", "show", "search"),
	"apt-cache": subcommands("policy", "show", "search", "depends", "rdepends", "showpkg"),
	"dpkg":      onlyFlags("-l", "-s", "-L", "-S", "--list", "--status", "--listfiles", "--search", "--get-selections", "-p", "--print-avail"),
	"wg":        subcommands("show"),
	"find":      noFlags("-exec", "-execdir", "-ok", "-okdir", "-delete", "-fprint", "-fprint0", "-fprintf", "-fls"),
	"curl": noFlags("-o", "--output", "-O", "--remote-name", "--remote-name-all", "-T", "--upload-file", "-d", "--data", "--data-raw",
		"--data-binary", "--data-urlencode", "--json", "-F", "--form", "--form-string", "-X", "--request", "-K", "--config", "-c", "--cookie-jar",
		"-D", "--dump-header", "--trace", "--trace-ascii", "--libcurl", "--stderr", "-u", "--user"),
	"nginx":    onlyFlags("-t", "-T", "-v", "-V"),
	"openssl":  subcommands("x509", "s_client", "version", "verify", "crl", "req"),
	"certbot":  subcommands("certificates"),
	"ufw":      subcommands("status"),
	"iptables": onlyFlags("-L", "-S", "-n", "-v", "--list", "--list-rules", "--line-numbers", "-t", "nat", "filter", "mangle", "raw", "-x"),
	"nft":      subcommands("list"),
}

// top без -b ждёт терминал, а без -n не завершается.
func topRule(args []string) error {
	short := ""
	for _, a := range args {
		if strings.HasPrefix(a, "-") && !strings.HasPrefix(a, "--") {
			short += a[1:]
		}
	}
	if !strings.Contains(short, "b") || !strings.Contains(short, "n") {
		return errors.New("top — только с -b -n 1 (иначе не завершится)")
	}
	return nil
}

func noSecrets(args []string) error {
	for _, a := range args {
		if strings.HasPrefix(strings.ToLower(a), "secret") {
			return errors.New("секреты Kubernetes в режиме чтения не показываются — используйте run_command")
		}
	}
	return nil
}

// sensitive — пути с ключами и паролями. Их можно прочитать только через run_command (с вашим подтверждением).
var sensitive = []string{"shadow", "gshadow", "/.ssh", "id_rsa", "id_ed25519", "id_ecdsa", "authorized_keys", "/etc/wireguard",
	"/etc/rackly-mcp", "/var/lib/rackly-mcp", ".kube", "kubeconfig", "/etc/kubernetes/pki", "/etc/ssl/private", "privkey",
	".pem", ".key", "/etc/openvpn", ".ovpn", ".env", "credentials", ".netrc", ".pgpass", ".git-credentials", "/proc/kcore", "environ", "sudoers", ".bash_history"}

func statsNoStream(args []string) error {
	if firstWord(args) == "stats" {
		for _, a := range args {
			if a == "--no-stream" {
				return nil
			}
		}
		return errors.New("docker stats — только с --no-stream")
	}
	return nil
}

func onlyFlags(allowed ...string) argRule {
	return func(args []string) error {
		for _, a := range args {
			if !strings.HasPrefix(a, "-") {
				continue
			}
			ok := false
			for _, f := range allowed {
				if a == f {
					ok = true
				}
			}
			if !ok {
				return fmt.Errorf("флаг %s не разрешён в режиме чтения", a)
			}
		}
		return nil
	}
}

// checkReadonly возвращает nil, если команда считается безопасной для чтения.
func checkReadonly(command string) error {
	c := strings.TrimSpace(command)
	if c == "" {
		return errors.New("пустая команда")
	}
	for _, bad := range []string{";", "&", ">", "<", "`", "$(", "${", "\n", "\r", "||", "\\"} {
		if strings.Contains(c, bad) {
			return fmt.Errorf("в режиме чтения нельзя использовать %q (перенаправления, цепочки команд, подстановки)", bad)
		}
	}
	low := strings.ToLower(c)
	for _, p := range sensitive {
		if strings.Contains(low, p) {
			return fmt.Errorf("%q похоже на файл с ключами или паролями — его можно прочитать только через run_command", p)
		}
	}
	for _, seg := range strings.Split(c, "|") {
		words := splitWords(seg)
		if len(words) == 0 {
			return errors.New("пустая часть конвейера")
		}
		name := words[0]
		if strings.ContainsAny(name, "/=") {
			return fmt.Errorf("%q: в режиме чтения — только команды по имени, без путей и переменных", name)
		}
		rule, ok := readonlyRules[name]
		if !ok {
			return fmt.Errorf("команды %q нет в списке читающих — используйте run_command", name)
		}
		if err := rule(words[1:]); err != nil {
			return fmt.Errorf("%s: %w", name, err)
		}
	}
	return nil
}

// splitWords делит по пробелам с учётом кавычек (без раскрытия переменных — они уже запрещены).
func splitWords(s string) []string {
	var out []string
	var cur bytes.Buffer
	in := byte(0)
	has := false
	for i := 0; i < len(s); i++ {
		ch := s[i]
		switch {
		case in != 0:
			if ch == in {
				in = 0
			} else {
				cur.WriteByte(ch)
			}
		case ch == '\'' || ch == '"':
			in, has = ch, true
		case ch == ' ' || ch == '\t':
			if has || cur.Len() > 0 {
				out = append(out, cur.String())
				cur.Reset()
				has = false
			}
		default:
			cur.WriteByte(ch)
		}
	}
	if has || cur.Len() > 0 {
		out = append(out, cur.String())
	}
	return out
}

// statusScript — сводка состояния сервера одной командой.
const statusScript = `export LC_ALL=C
echo "host: $(hostname)  $(. /etc/os-release 2>/dev/null; echo "$PRETTY_NAME")  kernel $(uname -r)"
echo "uptime: $(uptime)"
echo; echo "== Память"; free -h
echo; echo "== Диски"; df -hT -x tmpfs -x devtmpfs -x squashfs -x overlay 2>/dev/null || df -h
echo; echo "== Упавшие службы"; systemctl --failed --no-legend --plain 2>/dev/null | head -20; [ -z "$(systemctl --failed --no-legend 2>/dev/null)" ] && echo "нет"
echo; echo "== Топ по CPU"; ps -eo pid,user,%cpu,%mem,etime,comm --sort=-%cpu | head -8
echo; echo "== Топ по памяти"; ps -eo pid,user,%cpu,%mem,rss,comm --sort=-%mem | head -6
if command -v docker >/dev/null 2>&1; then echo; echo "== Docker"; docker ps --format '{{.Names}}\t{{.Status}}' 2>/dev/null | head -25; fi
if command -v wg >/dev/null 2>&1; then echo; echo "== WireGuard"; wg show 2>/dev/null | grep -E '^(interface|peer|  latest handshake|  transfer)' | head -30; fi
echo; echo "== Последние ошибки журнала (1 ч)"; journalctl -p err --since "1 hour ago" --no-pager -q 2>/dev/null | tail -15
true`
