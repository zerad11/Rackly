package main

import (
	"encoding/json"
	"fmt"
	"net"
	"os"
	"strings"
)

// ServerConf — сервер, на котором можно выполнять команды.
type ServerConf struct {
	Name        string `json:"name"`
	Description string `json:"description,omitempty"`
	// Local: команды выполняются на этой же машине (без SSH).
	Local bool `json:"local,omitempty"`
	// SSH: user@host (или host). Ключ — Key, порт — Port.
	SSH  string `json:"ssh,omitempty"`
	Port int    `json:"port,omitempty"`
	Key  string `json:"key,omitempty"`
	// Mode: "readonly" (по умолчанию) — только читающие команды; "full" — любые (с подтверждением в Claude).
	Mode string `json:"mode,omitempty"`
}

func (s ServerConf) Full() bool { return s.Mode == "full" }

type Config struct {
	Listen    string `json:"listen"`
	PublicURL string `json:"public_url"`
	StateDir  string `json:"state_dir"`
	// AllowCIDRs: откуда принимать запросы к /mcp, /token и /register. Пусто — откуда угодно.
	// По умолчанию — исходящие адреса Anthropic и localhost. Страница входа (/authorize) открывается
	// в вашем браузере, поэтому для неё ограничения нет.
	AllowCIDRs []string `json:"allow_cidrs"`
	// TrustProxy: брать адрес клиента из X-Forwarded-For, если запрос пришёл с localhost (Caddy).
	TrustProxy bool `json:"trust_proxy"`
	// RedirectURIs: куда разрешено возвращать после входа. Loopback (Claude Code) — AllowLoopbackRedirect.
	RedirectURIs          []string `json:"redirect_uris"`
	AllowLoopbackRedirect bool     `json:"allow_loopback_redirect"`

	MaxOutput       int `json:"max_output"`
	DefaultTimeout  int `json:"default_timeout"`
	MaxTimeout      int `json:"max_timeout"`
	AccessTTLMin    int `json:"access_token_minutes"`
	RefreshTTLDays  int `json:"refresh_token_days"`
	PairCodeMinutes int `json:"pair_code_minutes"`

	Servers []ServerConf `json:"servers"`

	nets []*net.IPNet
}

var AnthropicEgress = "160.79.104.0/21"

func defaultConfig() Config {
	return Config{
		Listen:                "127.0.0.1:8765",
		StateDir:              "/var/lib/rackly-mcp",
		AllowCIDRs:            []string{AnthropicEgress, "127.0.0.0/8", "::1/128"},
		TrustProxy:            true,
		RedirectURIs:          []string{"https://claude.ai/api/mcp/auth_callback", "https://claude.com/api/mcp/auth_callback"},
		AllowLoopbackRedirect: true,
		MaxOutput:             30000,
		DefaultTimeout:        60,
		MaxTimeout:            600,
		AccessTTLMin:          60,
		RefreshTTLDays:        30,
		PairCodeMinutes:       10,
	}
}

func loadConfig(path string) (*Config, error) {
	b, err := os.ReadFile(path)
	if err != nil {
		return nil, err
	}
	c := defaultConfig()
	if err := json.Unmarshal(b, &c); err != nil {
		return nil, fmt.Errorf("%s: %w", path, err)
	}
	return &c, c.validate()
}

func (c *Config) validate() error {
	c.PublicURL = strings.TrimRight(c.PublicURL, "/")
	if c.PublicURL == "" {
		return fmt.Errorf("public_url не задан (например https://mcp.example.com)")
	}
	if !strings.HasPrefix(c.PublicURL, "https://") && !strings.HasPrefix(c.PublicURL, "http://127.0.0.1") && !strings.HasPrefix(c.PublicURL, "http://localhost") {
		return fmt.Errorf("public_url должен начинаться с https://")
	}
	if c.MaxOutput < 1000 {
		c.MaxOutput = 1000
	}
	if c.DefaultTimeout <= 0 {
		c.DefaultTimeout = 60
	}
	if c.MaxTimeout < c.DefaultTimeout {
		c.MaxTimeout = c.DefaultTimeout
	}
	if c.AccessTTLMin <= 0 {
		c.AccessTTLMin = 60
	}
	if c.RefreshTTLDays <= 0 {
		c.RefreshTTLDays = 30
	}
	if c.PairCodeMinutes <= 0 {
		c.PairCodeMinutes = 10
	}
	c.nets = nil
	for _, s := range c.AllowCIDRs {
		_, n, err := net.ParseCIDR(strings.TrimSpace(s))
		if err != nil {
			return fmt.Errorf("allow_cidrs: %q: %w", s, err)
		}
		c.nets = append(c.nets, n)
	}
	seen := map[string]bool{}
	for i, s := range c.Servers {
		if s.Name == "" {
			return fmt.Errorf("servers[%d]: нет name", i)
		}
		if seen[s.Name] {
			return fmt.Errorf("servers: имя %q повторяется", s.Name)
		}
		seen[s.Name] = true
		if !s.Local && s.SSH == "" {
			return fmt.Errorf("сервер %q: укажите local: true или ssh: \"user@host\"", s.Name)
		}
		if s.Mode == "" {
			c.Servers[i].Mode = "readonly"
		} else if s.Mode != "readonly" && s.Mode != "full" {
			return fmt.Errorf("сервер %q: mode должен быть readonly или full", s.Name)
		}
	}
	return nil
}

func (c *Config) server(name string) (ServerConf, bool) {
	for _, s := range c.Servers {
		if strings.EqualFold(s.Name, name) {
			return s, true
		}
	}
	return ServerConf{}, false
}

func (c *Config) ipAllowed(ip net.IP) bool {
	if len(c.nets) == 0 {
		return true
	}
	if ip == nil {
		return false
	}
	for _, n := range c.nets {
		if n.Contains(ip) {
			return true
		}
	}
	return false
}
