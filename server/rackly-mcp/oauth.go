package main

import (
	"crypto/sha256"
	"crypto/subtle"
	"encoding/base64"
	"encoding/json"
	"html/template"
	"log"
	"net"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"time"
)

// OAuth 2.1 для коннектора Claude: Dynamic Client Registration (RFC 7591), PKCE S256,
// метаданные RFC 8414 / RFC 9728. Вход подтверждается одноразовым кодом из «rackly-mcp pair».

type authCode struct {
	clientID    string
	redirectURI string
	challenge   string
	expires     time.Time
}

type OAuth struct {
	cfg   *Config
	store *Store

	mu    sync.Mutex
	codes map[string]authCode
	fails []time.Time // неудачные попытки ввода кода (общий лимит)
}

func newOAuth(cfg *Config, st *Store) *OAuth {
	return &OAuth{cfg: cfg, store: st, codes: map[string]authCode{}}
}

func (o *OAuth) resource() string { return o.cfg.PublicURL + "/mcp" }

func (o *OAuth) routes(mux *http.ServeMux, guard func(http.HandlerFunc) http.HandlerFunc) {
	prm := func(w http.ResponseWriter, r *http.Request) {
		writeJSON(w, 200, map[string]any{
			"resource":                 o.resource(),
			"authorization_servers":    []string{o.cfg.PublicURL},
			"bearer_methods_supported": []string{"header"},
			"scopes_supported":         []string{"rackly"},
			"resource_name":            "Rackly MCP",
		})
	}
	mux.HandleFunc("GET /.well-known/oauth-protected-resource", prm)
	mux.HandleFunc("GET /.well-known/oauth-protected-resource/mcp", prm)
	asm := func(w http.ResponseWriter, r *http.Request) {
		writeJSON(w, 200, map[string]any{
			"issuer":                                o.cfg.PublicURL,
			"authorization_endpoint":                o.cfg.PublicURL + "/authorize",
			"token_endpoint":                        o.cfg.PublicURL + "/token",
			"registration_endpoint":                 o.cfg.PublicURL + "/register",
			"response_types_supported":              []string{"code"},
			"grant_types_supported":                 []string{"authorization_code", "refresh_token"},
			"code_challenge_methods_supported":      []string{"S256"},
			"token_endpoint_auth_methods_supported": []string{"none"},
			"scopes_supported":                      []string{"rackly", "offline_access"},
		})
	}
	mux.HandleFunc("GET /.well-known/oauth-authorization-server", asm)
	mux.HandleFunc("GET /.well-known/oauth-authorization-server/mcp", asm)
	mux.HandleFunc("POST /register", guard(o.register))
	mux.HandleFunc("GET /authorize", o.authorizePage)
	mux.HandleFunc("POST /authorize", o.authorizeSubmit)
	mux.HandleFunc("POST /token", guard(o.token))
}

// redirectAllowed: точное совпадение со списком из конфига или loopback-адрес Claude Code на любом порту.
func (o *OAuth) redirectAllowed(u string) bool {
	for _, a := range o.cfg.RedirectURIs {
		if u == a {
			return true
		}
	}
	if !o.cfg.AllowLoopbackRedirect {
		return false
	}
	p, err := url.Parse(u)
	if err != nil || p.Scheme != "http" || p.User != nil || p.Fragment != "" {
		return false
	}
	h := p.Hostname()
	return h == "localhost" || h == "127.0.0.1" || h == "::1"
}

// sameRedirect сравнивает с зарегистрированным адресом; у loopback порт не учитывается (RFC 8252 §7.3).
func sameRedirect(registered, got string) bool {
	if registered == got {
		return true
	}
	a, err1 := url.Parse(registered)
	b, err2 := url.Parse(got)
	if err1 != nil || err2 != nil {
		return false
	}
	loop := func(h string) bool { return h == "localhost" || h == "127.0.0.1" || h == "::1" }
	return a.Scheme == "http" && b.Scheme == "http" && loop(a.Hostname()) && a.Hostname() == b.Hostname() &&
		a.Path == b.Path && a.RawQuery == b.RawQuery
}

func (o *OAuth) register(w http.ResponseWriter, r *http.Request) {
	var req struct {
		RedirectURIs []string `json:"redirect_uris"`
		ClientName   string   `json:"client_name"`
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 64<<10)).Decode(&req); err != nil {
		writeJSON(w, 400, map[string]string{"error": "invalid_client_metadata", "error_description": "bad JSON"})
		return
	}
	if len(req.RedirectURIs) == 0 || len(req.RedirectURIs) > 10 {
		writeJSON(w, 400, map[string]string{"error": "invalid_redirect_uri", "error_description": "redirect_uris required"})
		return
	}
	for _, u := range req.RedirectURIs {
		if !o.redirectAllowed(u) {
			writeJSON(w, 400, map[string]string{"error": "invalid_redirect_uri", "error_description": "redirect_uri not allowed: " + u})
			return
		}
	}
	name := req.ClientName
	if len(name) > 100 {
		name = name[:100]
	}
	c := &Client{ID: "rkc_" + randToken(16), Name: name, RedirectURIs: req.RedirectURIs, Created: time.Now()}
	if err := o.store.addClient(c); err != nil {
		writeJSON(w, 500, map[string]string{"error": "server_error"})
		return
	}
	log.Printf("oauth: зарегистрирован клиент %s (%q) с %s", c.ID, name, clientIP(r, o.cfg))
	writeJSON(w, 201, map[string]any{
		"client_id":                  c.ID,
		"client_id_issued_at":        c.Created.Unix(),
		"client_name":                name,
		"redirect_uris":              c.RedirectURIs,
		"token_endpoint_auth_method": "none",
		"grant_types":                []string{"authorization_code", "refresh_token"},
		"response_types":             []string{"code"},
	})
}

type authParams struct {
	ClientID, RedirectURI, State, Challenge, Method, Scope, Resource, ResponseType string
}

func readAuthParams(v url.Values) authParams {
	return authParams{
		ClientID: v.Get("client_id"), RedirectURI: v.Get("redirect_uri"), State: v.Get("state"),
		Challenge: v.Get("code_challenge"), Method: v.Get("code_challenge_method"),
		Scope: v.Get("scope"), Resource: v.Get("resource"), ResponseType: v.Get("response_type"),
	}
}

// validate возвращает текст ошибки, которую нельзя отправить на redirect_uri (клиент или адрес не те).
func (o *OAuth) validate(p authParams) (*Client, string) {
	c := o.store.client(p.ClientID)
	if c == nil {
		return nil, "Неизвестный клиент. Удалите коннектор в Claude и добавьте снова."
	}
	ok := false
	for _, u := range c.RedirectURIs {
		if sameRedirect(u, p.RedirectURI) {
			ok = true
		}
	}
	if !ok {
		return nil, "Адрес возврата не совпадает с зарегистрированным."
	}
	return c, ""
}

func (o *OAuth) authorizePage(w http.ResponseWriter, r *http.Request) {
	p := readAuthParams(r.URL.Query())
	c, bad := o.validate(p)
	if bad != "" {
		renderPage(w, 400, pageData{Error: bad})
		return
	}
	if p.ResponseType != "code" || p.Challenge == "" || p.Method != "S256" {
		redirectErr(w, r, p, "invalid_request", "PKCE S256 and response_type=code are required", o.cfg.PublicURL)
		return
	}
	renderPage(w, 200, pageData{P: p, Client: clientLabel(c), Host: hostOf(p.RedirectURI)})
}

func (o *OAuth) tooManyFails() bool {
	o.mu.Lock()
	defer o.mu.Unlock()
	cut := time.Now().Add(-10 * time.Minute)
	keep := o.fails[:0]
	for _, t := range o.fails {
		if t.After(cut) {
			keep = append(keep, t)
		}
	}
	o.fails = keep
	return len(o.fails) >= 20
}

func (o *OAuth) authorizeSubmit(w http.ResponseWriter, r *http.Request) {
	r.Body = http.MaxBytesReader(w, r.Body, 16<<10)
	if err := r.ParseForm(); err != nil {
		renderPage(w, 400, pageData{Error: "Некорректная форма."})
		return
	}
	p := readAuthParams(r.PostForm)
	c, bad := o.validate(p)
	if bad != "" {
		renderPage(w, 400, pageData{Error: bad})
		return
	}
	if p.ResponseType != "code" || p.Challenge == "" || p.Method != "S256" {
		redirectErr(w, r, p, "invalid_request", "PKCE S256 required", o.cfg.PublicURL)
		return
	}
	if r.PostForm.Get("action") == "deny" {
		redirectErr(w, r, p, "access_denied", "denied by user", o.cfg.PublicURL)
		return
	}
	data := pageData{P: p, Client: clientLabel(c), Host: hostOf(p.RedirectURI)}
	if o.tooManyFails() {
		data.Error = "Слишком много неверных попыток. Подождите 10 минут."
		renderPage(w, 429, data)
		return
	}
	if err := usePairCode(o.cfg.StateDir, r.PostForm.Get("code")); err != nil {
		o.mu.Lock()
		o.fails = append(o.fails, time.Now())
		o.mu.Unlock()
		log.Printf("oauth: неверный код подключения с %s", clientIP(r, o.cfg))
		data.Error = err.Error()
		if err == errPairWrong {
			data.Error = "Неверный код. После 5 ошибок код сгорает — тогда снова выполните rackly-mcp pair."
		}
		renderPage(w, 403, data)
		return
	}
	code := randToken(32)
	o.mu.Lock()
	for k, v := range o.codes {
		if time.Now().After(v.expires) {
			delete(o.codes, k)
		}
	}
	o.codes[code] = authCode{clientID: c.ID, redirectURI: p.RedirectURI, challenge: p.Challenge, expires: time.Now().Add(5 * time.Minute)}
	o.mu.Unlock()
	log.Printf("oauth: вход подтверждён для клиента %s (%q)", c.ID, c.Name)
	u, _ := url.Parse(p.RedirectURI)
	q := u.Query()
	q.Set("code", code)
	if p.State != "" {
		q.Set("state", p.State)
	}
	q.Set("iss", o.cfg.PublicURL)
	u.RawQuery = q.Encode()
	http.Redirect(w, r, u.String(), http.StatusFound)
}

func redirectErr(w http.ResponseWriter, r *http.Request, p authParams, code, desc, iss string) {
	u, err := url.Parse(p.RedirectURI)
	if err != nil {
		renderPage(w, 400, pageData{Error: desc})
		return
	}
	q := u.Query()
	q.Set("error", code)
	q.Set("error_description", desc)
	if p.State != "" {
		q.Set("state", p.State)
	}
	q.Set("iss", iss)
	u.RawQuery = q.Encode()
	http.Redirect(w, r, u.String(), http.StatusFound)
}

func (o *OAuth) token(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	r.Body = http.MaxBytesReader(w, r.Body, 16<<10)
	if err := r.ParseForm(); err != nil {
		tokenErr(w, 400, "invalid_request", "form body expected")
		return
	}
	f := r.PostForm
	clientID := f.Get("client_id")
	if clientID == "" {
		if u, _, ok := r.BasicAuth(); ok {
			clientID = u
		}
	}
	access := time.Duration(o.cfg.AccessTTLMin) * time.Minute
	refresh := time.Duration(o.cfg.RefreshTTLDays) * 24 * time.Hour
	switch f.Get("grant_type") {
	case "authorization_code":
		code := f.Get("code")
		o.mu.Lock()
		ac, ok := o.codes[code]
		delete(o.codes, code) // одноразовый
		o.mu.Unlock()
		if !ok || time.Now().After(ac.expires) || ac.clientID != clientID || !sameRedirect(ac.redirectURI, f.Get("redirect_uri")) {
			tokenErr(w, 400, "invalid_grant", "code is invalid or expired")
			return
		}
		sum := sha256.Sum256([]byte(f.Get("code_verifier")))
		if subtle.ConstantTimeCompare([]byte(base64.RawURLEncoding.EncodeToString(sum[:])), []byte(ac.challenge)) != 1 {
			tokenErr(w, 400, "invalid_grant", "PKCE verification failed")
			return
		}
		a, rt, err := o.store.issue(clientID, access, refresh, "")
		if err != nil {
			tokenErr(w, 500, "server_error", "")
			return
		}
		writeTokens(w, a, rt, access)
	case "refresh_token":
		old := f.Get("refresh_token")
		t, ok := o.store.check(old, "refresh")
		if !ok || (clientID != "" && t.ClientID != clientID) {
			tokenErr(w, 400, "invalid_grant", "refresh token is invalid or expired")
			return
		}
		a, rt, err := o.store.issue(t.ClientID, access, refresh, old)
		if err != nil {
			tokenErr(w, 500, "server_error", "")
			return
		}
		writeTokens(w, a, rt, access)
	default:
		tokenErr(w, 400, "unsupported_grant_type", "")
	}
}

func writeTokens(w http.ResponseWriter, a, r string, ttl time.Duration) {
	writeJSON(w, 200, map[string]any{
		"access_token": a, "token_type": "Bearer", "expires_in": int(ttl.Seconds()),
		"refresh_token": r, "scope": "rackly",
	})
}

func tokenErr(w http.ResponseWriter, code int, e, desc string) {
	m := map[string]string{"error": e}
	if desc != "" {
		m["error_description"] = desc
	}
	writeJSON(w, code, m)
}

// bearer проверяет токен; при отказе отвечает 401 с указателем на метаданные.
func (o *OAuth) bearer(w http.ResponseWriter, r *http.Request) (*Token, bool) {
	h := r.Header.Get("Authorization")
	tok := ""
	if len(h) > 7 && strings.EqualFold(h[:7], "bearer ") {
		tok = strings.TrimSpace(h[7:])
	}
	if t, ok := o.store.check(tok, "access"); ok {
		return t, true
	}
	v := `Bearer resource_metadata="` + o.cfg.PublicURL + `/.well-known/oauth-protected-resource"`
	if tok != "" {
		v += `, error="invalid_token"`
	}
	w.Header().Set("WWW-Authenticate", v)
	writeJSON(w, 401, map[string]string{"error": "unauthorized"})
	return nil, false
}

// ---- helpers ----

func writeJSON(w http.ResponseWriter, code int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(v)
}

func clientIP(r *http.Request, cfg *Config) net.IP {
	host, _, err := net.SplitHostPort(r.RemoteAddr)
	if err != nil {
		host = r.RemoteAddr
	}
	ip := net.ParseIP(host)
	if cfg.TrustProxy && ip != nil && ip.IsLoopback() {
		if xff := r.Header.Get("X-Forwarded-For"); xff != "" {
			parts := strings.Split(xff, ",")
			if p := net.ParseIP(strings.TrimSpace(parts[len(parts)-1])); p != nil {
				return p
			}
		}
	}
	return ip
}

func hostOf(u string) string {
	if p, err := url.Parse(u); err == nil {
		return p.Host
	}
	return u
}

func clientLabel(c *Client) string {
	if c.Name != "" {
		return c.Name
	}
	return "Клиент MCP"
}

type pageData struct {
	P      authParams
	Client string
	Host   string
	Error  string
}

var pageTmpl = template.Must(template.New("p").Parse(`<!doctype html>
<html lang="ru"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>Rackly MCP — подключение</title>
<style>
:root{--bg:#f6f7f9;--card:#fff;--fg:#14171c;--mut:#5d6673;--acc:#0f7a5c;--err:#b3261e;--line:#d9dde3}
@media (prefers-color-scheme:dark){:root{--bg:#101215;--card:#1a1d22;--fg:#e8eaed;--mut:#9aa3ad;--acc:#4cc79c;--err:#f2b8b5;--line:#2c3138}}
*{box-sizing:border-box}body{margin:0;background:var(--bg);color:var(--fg);font:16px/1.45 system-ui,-apple-system,Segoe UI,Roboto,sans-serif}
main{max-width:420px;margin:0 auto;padding:32px 16px}
.card{background:var(--card);border:1px solid var(--line);border-radius:14px;padding:22px}
h1{font-size:20px;margin:0 0 6px}p{margin:8px 0;color:var(--mut)}b{color:var(--fg)}
input{width:100%;font:600 24px/1.2 ui-monospace,SFMono-Regular,Menlo,monospace;letter-spacing:3px;text-align:center;text-transform:uppercase;
padding:12px;margin:14px 0 6px;border:1px solid var(--line);border-radius:10px;background:var(--bg);color:var(--fg)}
.row{display:flex;gap:10px;margin-top:14px}
button{flex:1;padding:12px;border-radius:10px;border:1px solid var(--line);font:600 16px system-ui;background:transparent;color:var(--fg)}
button.go{background:var(--acc);border-color:var(--acc);color:#fff}
.err{color:var(--err);font-weight:600}
code{background:var(--bg);padding:2px 6px;border-radius:6px}
</style></head><body><main><div class="card">
<h1>Rackly MCP</h1>
{{if .P.ClientID}}
<p><b>{{.Client}}</b> просит доступ к вашим серверам.</p>
<p>После входа вернёт на: <b>{{.Host}}</b></p>
<p>Введите код, который покажет на сервере команда <code>rackly-mcp pair</code>.</p>
{{if .Error}}<p class="err">{{.Error}}</p>{{end}}
<form method="post" action="authorize">
<input name="code" autocomplete="one-time-code" autocapitalize="characters" placeholder="XXXX-XXXX" maxlength="12" autofocus>
<input type="hidden" name="client_id" value="{{.P.ClientID}}"><input type="hidden" name="redirect_uri" value="{{.P.RedirectURI}}">
<input type="hidden" name="state" value="{{.P.State}}"><input type="hidden" name="code_challenge" value="{{.P.Challenge}}">
<input type="hidden" name="code_challenge_method" value="{{.P.Method}}"><input type="hidden" name="scope" value="{{.P.Scope}}">
<input type="hidden" name="resource" value="{{.P.Resource}}"><input type="hidden" name="response_type" value="{{.P.ResponseType}}">
<div class="row"><button name="action" value="deny">Отклонить</button><button class="go" name="action" value="allow">Разрешить</button></div>
</form>
{{else}}<p class="err">{{.Error}}</p>{{end}}
</div></main></body></html>`))

func renderPage(w http.ResponseWriter, code int, d pageData) {
	w.Header().Set("Content-Type", "text/html; charset=utf-8")
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("X-Frame-Options", "DENY")
	w.Header().Set("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; form-action 'self' https: http://localhost:* http://127.0.0.1:*; frame-ancestors 'none'")
	w.WriteHeader(code)
	_ = pageTmpl.Execute(w, d)
}
