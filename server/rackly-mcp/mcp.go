package main

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"log"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"
)

// MCP по Streamable HTTP: POST /mcp с JSON-RPC, ответы обычным JSON (без SSE-потока).

var supportedVersions = []string{"2025-11-25", "2025-06-18", "2025-03-26"}

type rpcReq struct {
	JSONRPC string          `json:"jsonrpc"`
	ID      json.RawMessage `json:"id,omitempty"`
	Method  string          `json:"method"`
	Params  json.RawMessage `json:"params,omitempty"`
}

type rpcErr struct {
	Code    int    `json:"code"`
	Message string `json:"message"`
}

type rpcResp struct {
	JSONRPC string          `json:"jsonrpc"`
	ID      json.RawMessage `json:"id"`
	Result  any             `json:"result,omitempty"`
	Error   *rpcErr         `json:"error,omitempty"`
}

type MCP struct {
	cfg   *Config
	oauth *OAuth
	audit *Audit
}

func (m *MCP) handle(w http.ResponseWriter, r *http.Request) {
	if o := r.Header.Get("Origin"); o != "" && !originAllowed(o, m.cfg) {
		http.Error(w, "origin not allowed", http.StatusForbidden)
		return
	}
	tok, ok := m.oauth.bearer(w, r)
	if !ok {
		return
	}
	switch r.Method {
	case http.MethodPost:
	case http.MethodGet, http.MethodDelete:
		w.Header().Set("Allow", "POST")
		http.Error(w, "use POST", http.StatusMethodNotAllowed)
		return
	default:
		http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
		return
	}
	body, err := readAll(r, 1<<20)
	if err != nil {
		writeJSON(w, 400, rpcResp{JSONRPC: "2.0", ID: json.RawMessage("null"), Error: &rpcErr{-32700, "parse error"}})
		return
	}
	body = bytes.TrimSpace(body)
	ctx := context.WithValue(r.Context(), ctxKey{}, callInfo{client: tok.ClientID, ip: clientIP(r, m.cfg).String()})
	if len(body) > 0 && body[0] == '[' {
		var reqs []rpcReq
		if json.Unmarshal(body, &reqs) != nil {
			writeJSON(w, 400, rpcResp{JSONRPC: "2.0", ID: json.RawMessage("null"), Error: &rpcErr{-32700, "parse error"}})
			return
		}
		var out []rpcResp
		for _, q := range reqs {
			if resp, has := m.dispatch(ctx, w, q); has {
				out = append(out, resp)
			}
		}
		if len(out) == 0 {
			w.WriteHeader(http.StatusAccepted)
			return
		}
		writeJSON(w, 200, out)
		return
	}
	var q rpcReq
	if json.Unmarshal(body, &q) != nil {
		writeJSON(w, 400, rpcResp{JSONRPC: "2.0", ID: json.RawMessage("null"), Error: &rpcErr{-32700, "parse error"}})
		return
	}
	resp, has := m.dispatch(ctx, w, q)
	if !has {
		w.WriteHeader(http.StatusAccepted)
		return
	}
	writeJSON(w, 200, resp)
}

type ctxKey struct{}
type callInfo struct{ client, ip string }

func (m *MCP) dispatch(ctx context.Context, w http.ResponseWriter, q rpcReq) (rpcResp, bool) {
	if len(q.ID) == 0 || string(q.ID) == "null" {
		return rpcResp{}, false // уведомление или ответ клиента
	}
	resp := rpcResp{JSONRPC: "2.0", ID: q.ID}
	switch q.Method {
	case "initialize":
		var p struct {
			ProtocolVersion string `json:"protocolVersion"`
		}
		_ = json.Unmarshal(q.Params, &p)
		ver := supportedVersions[0]
		for _, v := range supportedVersions {
			if v == p.ProtocolVersion {
				ver = v
			}
		}
		w.Header().Set("Mcp-Session-Id", randToken(16))
		resp.Result = map[string]any{
			"protocolVersion": ver,
			"capabilities":    map[string]any{"tools": map[string]any{"listChanged": false}},
			"serverInfo":      map[string]any{"name": "rackly-mcp", "title": "Rackly MCP", "version": version},
			"instructions":    m.instructions(),
		}
	case "ping":
		resp.Result = map[string]any{}
	case "tools/list":
		resp.Result = map[string]any{"tools": m.tools()}
	case "tools/call":
		var p struct {
			Name      string          `json:"name"`
			Arguments json.RawMessage `json:"arguments"`
		}
		if err := json.Unmarshal(q.Params, &p); err != nil {
			resp.Error = &rpcErr{-32602, "invalid params"}
			break
		}
		text, isErr, known := m.call(ctx, p.Name, p.Arguments)
		if !known {
			resp.Error = &rpcErr{-32602, "unknown tool: " + p.Name}
			break
		}
		resp.Result = map[string]any{"content": []map[string]any{{"type": "text", "text": text}}, "isError": isErr}
	case "resources/list":
		resp.Result = map[string]any{"resources": []any{}}
	case "prompts/list":
		resp.Result = map[string]any{"prompts": []any{}}
	default:
		resp.Error = &rpcErr{-32601, "method not found: " + q.Method}
	}
	return resp, true
}

func (m *MCP) instructions() string {
	return "Rackly MCP gives access to the user's Linux servers. Call list_servers first. " +
		"Use server_status for a quick health overview, run_readonly for diagnostic commands (no changes), " +
		"and run_command only when a change is really needed — say what it will change before calling it. " +
		"Servers in readonly mode refuse run_command. Prefer non-interactive flags (journalctl --no-pager, top -b -n 1, docker stats --no-stream). " +
		"Answer the user in the language they write in."
}

func (m *MCP) serverNames(withAll bool) []string {
	var names []string
	if withAll {
		names = append(names, "all")
	}
	for _, s := range m.cfg.Servers {
		names = append(names, s.Name)
	}
	return names
}

func (m *MCP) tools() []map[string]any {
	timeout := map[string]any{"type": "integer", "minimum": 1, "maximum": m.cfg.MaxTimeout,
		"description": fmt.Sprintf("Timeout in seconds (default %d)", m.cfg.DefaultTimeout)}
	return []map[string]any{
		{
			"name": "list_servers", "title": "Список серверов",
			"description": "List servers available to this connector: name, description, how it is reached and whether changes are allowed (mode full) or only reading (mode readonly).",
			"inputSchema": map[string]any{"type": "object", "properties": map[string]any{}},
			"annotations": map[string]any{"title": "Список серверов", "readOnlyHint": true, "openWorldHint": false},
		},
		{
			"name": "server_status", "title": "Состояние сервера",
			"description": "Health overview of a server: uptime and load, memory, disks, failed systemd units, top processes, Docker containers, WireGuard peers, recent journal errors. Use server \"all\" to check every server.",
			"inputSchema": map[string]any{"type": "object", "required": []string{"server"}, "properties": map[string]any{
				"server": map[string]any{"type": "string", "enum": m.serverNames(true), "description": "Server name or \"all\""},
			}},
			"annotations": map[string]any{"title": "Состояние сервера", "readOnlyHint": true, "openWorldHint": false},
		},
		{
			"name": "run_readonly", "title": "Команда для чтения",
			"description": "Run a read-only diagnostic command (ls, cat, df, free, ps, journalctl, systemctl status, docker ps/logs, kubectl get/describe/logs, ip, ss, curl GET…). " +
				"Pipes between allowed commands are fine; redirects, ;, &&, $(…) and files with keys or passwords are refused. If refused, use run_command instead. Use server \"all\" to run on every server.",
			"inputSchema": map[string]any{"type": "object", "required": []string{"server", "command"}, "properties": map[string]any{
				"server":      map[string]any{"type": "string", "enum": m.serverNames(true), "description": "Server name or \"all\""},
				"command":     map[string]any{"type": "string", "description": "Shell command"},
				"timeout_sec": timeout,
			}},
			"annotations": map[string]any{"title": "Команда для чтения", "readOnlyHint": true, "openWorldHint": false},
		},
		{
			"name": "run_command", "title": "Выполнить команду",
			"description": "Run any shell command on one server (bash -c, as the configured user). Can change the system: restart services, edit files, install packages. " +
				"Only for servers with mode full. Explain what the command will do before calling.",
			"inputSchema": map[string]any{"type": "object", "required": []string{"server", "command"}, "properties": map[string]any{
				"server":      map[string]any{"type": "string", "enum": m.serverNames(false), "description": "Server name"},
				"command":     map[string]any{"type": "string", "description": "Shell command"},
				"timeout_sec": timeout,
			}},
			"annotations": map[string]any{"title": "Выполнить команду", "readOnlyHint": false, "destructiveHint": true, "idempotentHint": false, "openWorldHint": false},
		},
	}
}

func (m *MCP) call(ctx context.Context, name string, raw json.RawMessage) (string, bool, bool) {
	var a struct {
		Server     string `json:"server"`
		Command    string `json:"command"`
		TimeoutSec int    `json:"timeout_sec"`
	}
	if len(raw) > 0 {
		if err := json.Unmarshal(raw, &a); err != nil {
			return "неверные аргументы: " + err.Error(), true, true
		}
	}
	timeout := time.Duration(m.cfg.DefaultTimeout) * time.Second
	if a.TimeoutSec > 0 {
		if a.TimeoutSec > m.cfg.MaxTimeout {
			a.TimeoutSec = m.cfg.MaxTimeout
		}
		timeout = time.Duration(a.TimeoutSec) * time.Second
	}
	switch name {
	case "list_servers":
		if len(m.cfg.Servers) == 0 {
			return "Серверы не настроены: добавьте их в /etc/rackly-mcp/config.json", false, true
		}
		var b strings.Builder
		for _, s := range m.cfg.Servers {
			how := "эта машина"
			if !s.Local {
				how = "ssh " + s.SSH
			}
			fmt.Fprintf(&b, "- %s (%s, mode %s)", s.Name, how, s.Mode)
			if s.Description != "" {
				b.WriteString(": " + s.Description)
			}
			b.WriteString("\n")
		}
		return b.String(), false, true
	case "server_status":
		return m.onServers(ctx, name, a.Server, statusScript, timeout, false)
	case "run_readonly":
		if err := checkReadonly(a.Command); err != nil {
			m.audit.log(ctx, name, a.Server, a.Command, "отказ: "+err.Error())
			return "Отказано: " + err.Error(), true, true
		}
		return m.onServers(ctx, name, a.Server, a.Command, timeout, false)
	case "run_command":
		if strings.TrimSpace(a.Command) == "" {
			return "пустая команда", true, true
		}
		return m.onServers(ctx, name, a.Server, a.Command, timeout, true)
	}
	return "", false, false
}

func (m *MCP) onServers(ctx context.Context, tool, server, command string, timeout time.Duration, write bool) (string, bool, bool) {
	var targets []ServerConf
	if strings.EqualFold(server, "all") && !write {
		targets = m.cfg.Servers
	} else if s, ok := m.cfg.server(server); ok {
		targets = []ServerConf{s}
	} else {
		return fmt.Sprintf("неизвестный сервер %q; есть: %s", server, strings.Join(m.serverNames(false), ", ")), true, true
	}
	if write && !targets[0].Full() {
		m.audit.log(ctx, tool, server, command, "отказ: сервер только для чтения")
		return fmt.Sprintf("Сервер %q в режиме только для чтения: run_command на нём выключен. "+
			"Чтобы разрешить изменения, поставьте \"mode\": \"full\" в /etc/rackly-mcp/config.json и перезапустите rackly-mcp.", targets[0].Name), true, true
	}
	shown := command
	if tool == "server_status" {
		shown = "(сводка состояния)"
	}
	results := make([]Result, len(targets))
	var wg sync.WaitGroup
	for i, s := range targets {
		wg.Add(1)
		go func(i int, s ServerConf) {
			defer wg.Done()
			r := run(ctx, m.cfg, s, command, timeout)
			r.Command = shown
			results[i] = r
			status := fmt.Sprintf("exit %d", r.Exit)
			if r.Err != "" {
				status = r.Err
			}
			m.audit.log(ctx, tool, s.Name, shown, fmt.Sprintf("%s, %.1fs", status, r.Duration.Seconds()))
		}(i, s)
	}
	wg.Wait()
	var b strings.Builder
	failed := 0
	for i, r := range results {
		if i > 0 {
			b.WriteString("\n")
		}
		b.WriteString(r.Text())
		if r.Err != "" {
			failed++
		}
	}
	return b.String(), failed == len(results), true
}

// ---- Журнал ----

type Audit struct {
	mu   sync.Mutex
	path string
}

func (a *Audit) log(ctx context.Context, tool, server, command, result string) {
	ci, _ := ctx.Value(ctxKey{}).(callInfo)
	rec := map[string]any{"time": time.Now().Format(time.RFC3339), "tool": tool, "server": server, "command": command,
		"result": result, "client": ci.client, "ip": ci.ip}
	j, _ := json.Marshal(rec)
	log.Printf("audit: %s", j)
	a.mu.Lock()
	defer a.mu.Unlock()
	f, err := os.OpenFile(a.path, os.O_APPEND|os.O_CREATE|os.O_WRONLY, 0o600)
	if err != nil {
		return
	}
	defer f.Close()
	_, _ = f.Write(append(j, '\n'))
}

func newAudit(dir string) *Audit { return &Audit{path: filepath.Join(dir, "audit.log")} }

func originAllowed(o string, cfg *Config) bool {
	switch {
	case o == cfg.PublicURL,
		o == "https://claude.ai", o == "https://claude.com",
		strings.HasSuffix(o, ".claude.ai") && strings.HasPrefix(o, "https://"),
		strings.HasPrefix(o, "http://localhost"), strings.HasPrefix(o, "http://127.0.0.1"):
		return true
	}
	return false
}

func readAll(r *http.Request, max int64) ([]byte, error) {
	var b bytes.Buffer
	_, err := b.ReadFrom(http.MaxBytesReader(nil, r.Body, max))
	return b.Bytes(), err
}
