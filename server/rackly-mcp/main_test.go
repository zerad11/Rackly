package main

import (
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"testing"
	"time"
)

func TestReadonlyRules(t *testing.T) {
	ok := []string{
		"df -h", "free -m", "uptime", "journalctl -u nginx --no-pager -n 50", "systemctl status nginx",
		"systemctl --failed", "ps aux | sort -k3 -nr | head", "docker ps -a", "docker logs --tail 100 api",
		"kubectl get pods -A", "kubectl logs -n api deploy/api --tail=200", "cat /proc/loadavg", "top -b -n 1",
		"ping -c 3 1.1.1.1", "grep -i error /var/log/syslog | tail -n 20", "ip addr", "ss -tlnp",
		"curl -s http://127.0.0.1:9090/-/healthy", "docker stats --no-stream", `grep "a b" /var/log/syslog`,
		"wg show", "apt list --upgradable", "dpkg -l", "find /var/log -name '*.gz' -mtime +7",
	}
	for _, c := range ok {
		if err := checkReadonly(c); err != nil {
			t.Errorf("должно пропускать %q: %v", c, err)
		}
	}
	bad := []string{
		"rm -rf /", "df -h; reboot", "echo hi > /etc/passwd", "cat /etc/shadow", "ls && reboot", "echo $(id)",
		"systemctl restart nginx", "journalctl -f", "journalctl --vacuum-time=1d", "tail -f /var/log/syslog",
		"docker rm -f api", "docker system prune -af", "docker compose up -d", "kubectl delete pod x",
		"kubectl get secret -A", "kubectl get secrets/db -o yaml", "kubectl config view --raw", "top",
		"ping 1.1.1.1", "ip link set eth0 down", "/bin/rm x", "FOO=1 ls", "cat ~/.ssh/id_ed25519",
		"curl -X POST http://x", "curl -d a=b http://x", "curl -so /tmp/x http://x", "find / -delete",
		"find / -exec rm {} ;", "sort -o /etc/x y", "awk '{system(\"id\")}'", "xargs rm", "env", "sudo ls",
		"cat /etc/wireguard/wg0.conf", "ls | ", "dmesg -c", "wg showconf wg0", "docker stats", "mount /dev/sdb1 /mnt",
		"ls \\\n; id",
	}
	for _, c := range bad {
		if err := checkReadonly(c); err == nil {
			t.Errorf("должно отказывать %q", c)
		}
	}
}

func TestRedirects(t *testing.T) {
	c := defaultConfig()
	c.PublicURL = "https://x.example"
	_ = c.validate()
	o := newOAuth(&c, nil)
	for _, u := range []string{"https://claude.ai/api/mcp/auth_callback", "http://localhost:3118/callback", "http://127.0.0.1:5/callback"} {
		if !o.redirectAllowed(u) {
			t.Errorf("должен разрешать %s", u)
		}
	}
	for _, u := range []string{"https://evil.example/cb", "https://claude.ai.evil.example/api/mcp/auth_callback", "http://10.0.0.1/cb", "javascript:alert(1)"} {
		if o.redirectAllowed(u) {
			t.Errorf("не должен разрешать %s", u)
		}
	}
	if !sameRedirect("http://localhost/callback", "http://localhost:4444/callback") {
		t.Error("loopback без порта должен совпадать")
	}
	if sameRedirect("http://localhost/callback", "http://localhost:4444/other") {
		t.Error("другой путь не должен совпадать")
	}
}

type env struct {
	t   *testing.T
	ts  *httptest.Server
	cfg *Config
	cl  *http.Client
}

func newEnv(t *testing.T, cidrs []string) *env {
	cfg := defaultConfig()
	cfg.StateDir = t.TempDir()
	cfg.AllowCIDRs = cidrs
	cfg.Servers = []ServerConf{
		{Name: "ro", Local: true},
		{Name: "rw", Local: true, Mode: "full"},
		{Name: "broken", SSH: "nobody@127.0.0.1", Port: 1},
	}
	e := &env{t: t, cfg: &cfg}
	mux := http.NewServeMux()
	e.ts = httptest.NewServer(mux)
	cfg.PublicURL = e.ts.URL
	if err := cfg.validate(); err != nil {
		t.Fatal(err)
	}
	st, err := openStore(cfg.StateDir)
	if err != nil {
		t.Fatal(err)
	}
	oauth := newOAuth(&cfg, st)
	m := &MCP{cfg: &cfg, oauth: oauth, audit: newAudit(cfg.StateDir)}
	guard := func(h http.HandlerFunc) http.HandlerFunc {
		return func(w http.ResponseWriter, r *http.Request) {
			if !cfg.ipAllowed(clientIP(r, &cfg)) {
				http.Error(w, "forbidden", 403)
				return
			}
			h(w, r)
		}
	}
	oauth.routes(mux, guard)
	mux.HandleFunc("/mcp", guard(m.handle))
	e.cl = &http.Client{CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}
	t.Cleanup(e.ts.Close)
	return e
}

func (e *env) do(method, path, ctype, body string, hdr map[string]string) (*http.Response, string) {
	req, _ := http.NewRequest(method, e.ts.URL+path, strings.NewReader(body))
	if ctype != "" {
		req.Header.Set("Content-Type", ctype)
	}
	for k, v := range hdr {
		req.Header.Set(k, v)
	}
	resp, err := e.cl.Do(req)
	if err != nil {
		e.t.Fatal(err)
	}
	b, _ := io.ReadAll(resp.Body)
	resp.Body.Close()
	return resp, string(b)
}

const cb = "https://claude.ai/api/mcp/auth_callback"

func pkce() (verifier, challenge string) {
	verifier = randToken(32)
	s := sha256.Sum256([]byte(verifier))
	return verifier, base64.RawURLEncoding.EncodeToString(s[:])
}

// login проходит весь OAuth и возвращает access и refresh.
func (e *env) login(clientID string) (string, string) {
	v, ch := pkce()
	code, err := newPairCode(e.cfg.StateDir, time.Minute)
	if err != nil {
		e.t.Fatal(err)
	}
	form := url.Values{"client_id": {clientID}, "redirect_uri": {cb}, "state": {"st1"}, "code_challenge": {ch},
		"code_challenge_method": {"S256"}, "response_type": {"code"}, "code": {strings.ToLower(code)}, "action": {"allow"}}
	resp, body := e.do("POST", "/authorize", "application/x-www-form-urlencoded", form.Encode(), nil)
	if resp.StatusCode != 302 {
		e.t.Fatalf("authorize: %d %s", resp.StatusCode, body)
	}
	loc, _ := url.Parse(resp.Header.Get("Location"))
	if loc.Host != "claude.ai" || loc.Query().Get("state") != "st1" || loc.Query().Get("iss") != e.cfg.PublicURL {
		e.t.Fatalf("плохой redirect: %s", loc)
	}
	tf := url.Values{"grant_type": {"authorization_code"}, "code": {loc.Query().Get("code")}, "redirect_uri": {cb}, "client_id": {clientID}, "code_verifier": {v}}
	resp, body = e.do("POST", "/token", "application/x-www-form-urlencoded", tf.Encode(), nil)
	if resp.StatusCode != 200 {
		e.t.Fatalf("token: %d %s", resp.StatusCode, body)
	}
	var tok struct{ AccessToken, RefreshToken string }
	var raw map[string]any
	_ = json.Unmarshal([]byte(body), &raw)
	tok.AccessToken, _ = raw["access_token"].(string)
	tok.RefreshToken, _ = raw["refresh_token"].(string)
	// повтор того же кода — отказ
	resp, _ = e.do("POST", "/token", "application/x-www-form-urlencoded", tf.Encode(), nil)
	if resp.StatusCode != 400 {
		e.t.Fatalf("повторный код должен отклоняться, got %d", resp.StatusCode)
	}
	return tok.AccessToken, tok.RefreshToken
}

func (e *env) rpc(token, method string, params any) map[string]any {
	b, _ := json.Marshal(map[string]any{"jsonrpc": "2.0", "id": 1, "method": method, "params": params})
	resp, body := e.do("POST", "/mcp", "application/json", string(b), map[string]string{"Authorization": "Bearer " + token, "Accept": "application/json, text/event-stream"})
	if resp.StatusCode != 200 {
		e.t.Fatalf("%s: %d %s", method, resp.StatusCode, body)
	}
	var out map[string]any
	if err := json.Unmarshal([]byte(body), &out); err != nil {
		e.t.Fatalf("%s: %v %s", method, err, body)
	}
	return out
}

func toolText(e *env, token, name string, args map[string]any) (string, bool) {
	out := e.rpc(token, "tools/call", map[string]any{"name": name, "arguments": args})
	res, ok := out["result"].(map[string]any)
	if !ok {
		e.t.Fatalf("%s: нет result: %v", name, out)
	}
	c := res["content"].([]any)[0].(map[string]any)
	return c["text"].(string), res["isError"].(bool)
}

func TestFlow(t *testing.T) {
	e := newEnv(t, []string{"127.0.0.0/8"})

	resp, _ := e.do("POST", "/mcp", "application/json", `{"jsonrpc":"2.0","id":1,"method":"initialize"}`, nil)
	if resp.StatusCode != 401 || !strings.Contains(resp.Header.Get("WWW-Authenticate"), `resource_metadata="`+e.ts.URL+`/.well-known/oauth-protected-resource"`) {
		t.Fatalf("без токена: %d %q", resp.StatusCode, resp.Header.Get("WWW-Authenticate"))
	}
	_, prm := e.do("GET", "/.well-known/oauth-protected-resource", "", "", nil)
	if !strings.Contains(prm, `"resource":"`+e.ts.URL+`/mcp"`) {
		t.Fatalf("PRM: %s", prm)
	}
	_, asm := e.do("GET", "/.well-known/oauth-authorization-server", "", "", nil)
	if !strings.Contains(asm, `"registration_endpoint"`) || !strings.Contains(asm, `"S256"`) {
		t.Fatalf("ASM: %s", asm)
	}

	resp, body := e.do("POST", "/register", "application/json", `{"redirect_uris":["https://evil.example/cb"]}`, nil)
	if resp.StatusCode != 400 {
		t.Fatalf("чужой redirect должен отклоняться: %d %s", resp.StatusCode, body)
	}
	resp, body = e.do("POST", "/register", "application/json", `{"client_name":"Claude","redirect_uris":["`+cb+`"],"token_endpoint_auth_method":"none"}`, nil)
	if resp.StatusCode != 201 {
		t.Fatalf("register: %d %s", resp.StatusCode, body)
	}
	var reg map[string]any
	_ = json.Unmarshal([]byte(body), &reg)
	cid := reg["client_id"].(string)

	_, ch := pkce()
	q := url.Values{"client_id": {cid}, "redirect_uri": {cb}, "state": {"s"}, "code_challenge": {ch}, "code_challenge_method": {"S256"}, "response_type": {"code"}}
	resp, page := e.do("GET", "/authorize?"+q.Encode(), "", "", nil)
	if resp.StatusCode != 200 || !strings.Contains(page, "claude.ai") || !strings.Contains(page, "Claude") {
		t.Fatalf("authorize page: %d", resp.StatusCode)
	}
	// неверный код
	code, _ := newPairCode(e.cfg.StateDir, time.Minute)
	q.Set("code", "AAAA-AAAA")
	resp, _ = e.do("POST", "/authorize", "application/x-www-form-urlencoded", q.Encode(), nil)
	if resp.StatusCode != 403 {
		t.Fatalf("неверный код: %d", resp.StatusCode)
	}
	_ = code

	access, refresh := e.login(cid)

	init := e.rpc(access, "initialize", map[string]any{"protocolVersion": "2025-06-18", "capabilities": map[string]any{}, "clientInfo": map[string]any{"name": "t", "version": "1"}})
	if init["result"].(map[string]any)["protocolVersion"] != "2025-06-18" {
		t.Fatalf("initialize: %v", init)
	}
	resp, _ = e.do("POST", "/mcp", "application/json", `{"jsonrpc":"2.0","method":"notifications/initialized"}`, map[string]string{"Authorization": "Bearer " + access})
	if resp.StatusCode != 202 {
		t.Fatalf("уведомление: %d", resp.StatusCode)
	}
	tl := e.rpc(access, "tools/list", nil)
	if n := len(tl["result"].(map[string]any)["tools"].([]any)); n != 4 {
		t.Fatalf("tools: %d", n)
	}

	if txt, _ := toolText(e, access, "list_servers", nil); !strings.Contains(txt, "rw") || !strings.Contains(txt, "mode full") {
		t.Fatalf("list_servers: %s", txt)
	}
	if txt, isErr := toolText(e, access, "run_readonly", map[string]any{"server": "ro", "command": "echo привет | tr а-я А-Я"}); isErr || !strings.Contains(txt, "код выхода 0") {
		t.Fatalf("run_readonly: %s", txt)
	}
	if txt, isErr := toolText(e, access, "run_readonly", map[string]any{"server": "ro", "command": "rm -rf /tmp/x"}); !isErr || !strings.Contains(txt, "Отказано") {
		t.Fatalf("run_readonly rm: %s", txt)
	}
	if txt, isErr := toolText(e, access, "run_command", map[string]any{"server": "ro", "command": "touch /tmp/x"}); !isErr || !strings.Contains(txt, "только для чтения") {
		t.Fatalf("run_command ro: %s", txt)
	}
	if txt, isErr := toolText(e, access, "run_command", map[string]any{"server": "rw", "command": "echo out; echo err >&2; exit 3"}); isErr || !strings.Contains(txt, "код выхода 3") || !strings.Contains(txt, "--- stderr ---\nerr") {
		t.Fatalf("run_command rw: %s", txt)
	}
	if txt, _ := toolText(e, access, "run_command", map[string]any{"server": "rw", "command": "sleep 30", "timeout_sec": 1}); !strings.Contains(txt, "таймауту") {
		t.Fatalf("таймаут: %s", txt)
	}
	if txt, _ := toolText(e, access, "run_command", map[string]any{"server": "rw", "command": "yes | head -c 200000"}); !strings.Contains(txt, "пропущено") || len(txt) > 40000 {
		t.Fatalf("обрезка вывода: %d", len(txt))
	}
	if txt, _ := toolText(e, access, "server_status", map[string]any{"server": "all"}); !strings.Contains(txt, "[ro]") || !strings.Contains(txt, "[broken]") || !strings.Contains(txt, "Память") {
		t.Fatalf("server_status all: %s", txt)
	}
	if txt, _ := toolText(e, access, "run_readonly", map[string]any{"server": "broken", "command": "uptime"}); !strings.Contains(txt, "ssh") {
		t.Fatalf("broken ssh: %s", txt)
	}
	unk := e.rpc(access, "tools/call", map[string]any{"name": "nope"})
	if unk["error"] == nil {
		t.Fatal("неизвестный инструмент должен давать ошибку")
	}

	// refresh с ротацией
	rf := url.Values{"grant_type": {"refresh_token"}, "refresh_token": {refresh}, "client_id": {cid}}
	resp, body = e.do("POST", "/token", "application/x-www-form-urlencoded", rf.Encode(), nil)
	if resp.StatusCode != 200 {
		t.Fatalf("refresh: %d %s", resp.StatusCode, body)
	}
	resp, body = e.do("POST", "/token", "application/x-www-form-urlencoded", rf.Encode(), nil)
	if resp.StatusCode != 400 || !strings.Contains(body, "invalid_grant") {
		t.Fatalf("старый refresh должен быть недействителен: %d %s", resp.StatusCode, body)
	}

	// revoke из «другого процесса»
	time.Sleep(20 * time.Millisecond)
	st2, _ := openStore(e.cfg.StateDir)
	if _, err := st2.revokeAll(); err != nil {
		t.Fatal(err)
	}
	resp, _ = e.do("POST", "/mcp", "application/json", `{"jsonrpc":"2.0","id":1,"method":"ping"}`, map[string]string{"Authorization": "Bearer " + access})
	if resp.StatusCode != 401 {
		t.Fatalf("после revoke токен должен не работать: %d", resp.StatusCode)
	}
}

func TestPKCEAndPairing(t *testing.T) {
	e := newEnv(t, nil)
	_, body := e.do("POST", "/register", "application/json", `{"redirect_uris":["`+cb+`"]}`, nil)
	var reg map[string]any
	_ = json.Unmarshal([]byte(body), &reg)
	cid := reg["client_id"].(string)
	_, ch := pkce()
	code, _ := newPairCode(e.cfg.StateDir, time.Minute)
	form := url.Values{"client_id": {cid}, "redirect_uri": {cb}, "code_challenge": {ch}, "code_challenge_method": {"S256"}, "response_type": {"code"}, "code": {code}, "action": {"allow"}}
	resp, _ := e.do("POST", "/authorize", "application/x-www-form-urlencoded", form.Encode(), nil)
	loc, _ := url.Parse(resp.Header.Get("Location"))
	tf := url.Values{"grant_type": {"authorization_code"}, "code": {loc.Query().Get("code")}, "redirect_uri": {cb}, "client_id": {cid}, "code_verifier": {"wrong-verifier-wrong-verifier-wrong-verifier"}}
	resp, body = e.do("POST", "/token", "application/x-www-form-urlencoded", tf.Encode(), nil)
	if resp.StatusCode != 400 || !strings.Contains(body, "invalid_grant") {
		t.Fatalf("неверный verifier: %d %s", resp.StatusCode, body)
	}
	// код подключения одноразовый
	resp, _ = e.do("POST", "/authorize", "application/x-www-form-urlencoded", form.Encode(), nil)
	if resp.StatusCode != 403 {
		t.Fatalf("повтор кода подключения: %d", resp.StatusCode)
	}
	// 5 неверных попыток сжигают код
	code, _ = newPairCode(e.cfg.StateDir, time.Minute)
	for i := 0; i < 5; i++ {
		form.Set("code", "ZZZZ-ZZZZ")
		e.do("POST", "/authorize", "application/x-www-form-urlencoded", form.Encode(), nil)
	}
	form.Set("code", code)
	resp, _ = e.do("POST", "/authorize", "application/x-www-form-urlencoded", form.Encode(), nil)
	if resp.StatusCode != 403 {
		t.Fatalf("код должен сгореть после 5 ошибок: %d", resp.StatusCode)
	}
	// отказ пользователя
	form.Set("action", "deny")
	resp, _ = e.do("POST", "/authorize", "application/x-www-form-urlencoded", form.Encode(), nil)
	if l := resp.Header.Get("Location"); resp.StatusCode != 302 || !strings.Contains(l, "error=access_denied") {
		t.Fatalf("deny: %d %s", resp.StatusCode, l)
	}
}

func TestIPGuard(t *testing.T) {
	e := newEnv(t, []string{"10.0.0.0/8"})
	resp, _ := e.do("POST", "/register", "application/json", `{"redirect_uris":["`+cb+`"]}`, nil)
	if resp.StatusCode != 403 {
		t.Fatalf("register с чужого адреса: %d", resp.StatusCode)
	}
	resp, _ = e.do("POST", "/mcp", "application/json", `{}`, nil)
	if resp.StatusCode != 403 {
		t.Fatalf("mcp с чужого адреса: %d", resp.StatusCode)
	}
	// через прокси (Caddy) берётся адрес из X-Forwarded-For
	resp, _ = e.do("POST", "/register", "application/json", `{"redirect_uris":["`+cb+`"]}`, map[string]string{"X-Forwarded-For": "10.1.2.3"})
	if resp.StatusCode != 201 {
		t.Fatalf("XFF из разрешённой сети: %d", resp.StatusCode)
	}
	// страница входа открыта для всех (её открывает браузер пользователя)
	resp, _ = e.do("GET", "/authorize?client_id=x", "", "", nil)
	if resp.StatusCode == 403 {
		t.Fatal("authorize не должен закрываться allow_cidrs")
	}
}
