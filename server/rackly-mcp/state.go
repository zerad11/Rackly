package main

import (
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"time"
)

type Client struct {
	ID           string    `json:"id"`
	Name         string    `json:"name"`
	RedirectURIs []string  `json:"redirect_uris"`
	Created      time.Time `json:"created"`
}

type Token struct {
	Kind     string    `json:"kind"` // access | refresh
	ClientID string    `json:"client"`
	Expires  time.Time `json:"expires"`
	Created  time.Time `json:"created"`
}

type stateData struct {
	Clients map[string]*Client `json:"clients"`
	Tokens  map[string]*Token  `json:"tokens"` // ключ — sha256 токена
}

// Store хранит клиентов и токены в state.json. Файл перечитывается, если его изменила
// команда rackly-mcp revoke, пока сервер работает.
type Store struct {
	mu    sync.Mutex
	path  string
	mtime time.Time
	d     stateData
}

const maxClients = 100

func openStore(dir string) (*Store, error) {
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return nil, err
	}
	s := &Store{path: filepath.Join(dir, "state.json")}
	s.mu.Lock()
	defer s.mu.Unlock()
	return s, s.reloadLocked(true)
}

func (s *Store) reloadLocked(force bool) error {
	st, err := os.Stat(s.path)
	if errors.Is(err, os.ErrNotExist) {
		s.d = stateData{Clients: map[string]*Client{}, Tokens: map[string]*Token{}}
		s.mtime = time.Time{}
		return nil
	}
	if err != nil {
		return err
	}
	if !force && st.ModTime().Equal(s.mtime) {
		return nil
	}
	b, err := os.ReadFile(s.path)
	if err != nil {
		return err
	}
	var d stateData
	if err := json.Unmarshal(b, &d); err != nil {
		return err
	}
	if d.Clients == nil {
		d.Clients = map[string]*Client{}
	}
	if d.Tokens == nil {
		d.Tokens = map[string]*Token{}
	}
	s.d = d
	s.mtime = st.ModTime()
	return nil
}

func (s *Store) saveLocked() error {
	now := time.Now()
	for k, t := range s.d.Tokens {
		if now.After(t.Expires) {
			delete(s.d.Tokens, k)
		}
	}
	b, err := json.MarshalIndent(s.d, "", " ")
	if err != nil {
		return err
	}
	tmp := s.path + ".tmp"
	if err := os.WriteFile(tmp, b, 0o600); err != nil {
		return err
	}
	if err := os.Rename(tmp, s.path); err != nil {
		return err
	}
	if st, err := os.Stat(s.path); err == nil {
		s.mtime = st.ModTime()
	}
	return nil
}

func (s *Store) addClient(c *Client) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	_ = s.reloadLocked(false)
	if len(s.d.Clients) >= maxClients {
		// Регистрация открыта для всех (так требует DCR), поэтому старые записи вытесняются.
		list := make([]*Client, 0, len(s.d.Clients))
		for _, c := range s.d.Clients {
			list = append(list, c)
		}
		sort.Slice(list, func(i, j int) bool { return list[i].Created.Before(list[j].Created) })
		for _, old := range list[:len(list)-maxClients+1] {
			if !s.clientHasTokensLocked(old.ID) {
				delete(s.d.Clients, old.ID)
			}
		}
	}
	s.d.Clients[c.ID] = c
	return s.saveLocked()
}

func (s *Store) clientHasTokensLocked(id string) bool {
	for _, t := range s.d.Tokens {
		if t.ClientID == id {
			return true
		}
	}
	return false
}

func (s *Store) client(id string) *Client {
	s.mu.Lock()
	defer s.mu.Unlock()
	_ = s.reloadLocked(false)
	if c, ok := s.d.Clients[id]; ok {
		cp := *c
		return &cp
	}
	return nil
}

func hashToken(t string) string {
	h := sha256.Sum256([]byte(t))
	return hex.EncodeToString(h[:])
}

func randToken(n int) string {
	b := make([]byte, n)
	if _, err := rand.Read(b); err != nil {
		panic(err)
	}
	return base64.RawURLEncoding.EncodeToString(b)
}

// issue выдаёт пару access + refresh. Если oldRefresh задан, он удаляется (ротация).
func (s *Store) issue(clientID string, access, refresh time.Duration, oldRefresh string) (string, string, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	_ = s.reloadLocked(false)
	if oldRefresh != "" {
		delete(s.d.Tokens, hashToken(oldRefresh))
	}
	now := time.Now()
	a, r := "rka_"+randToken(32), "rkr_"+randToken(32)
	s.d.Tokens[hashToken(a)] = &Token{Kind: "access", ClientID: clientID, Created: now, Expires: now.Add(access)}
	s.d.Tokens[hashToken(r)] = &Token{Kind: "refresh", ClientID: clientID, Created: now, Expires: now.Add(refresh)}
	return a, r, s.saveLocked()
}

func (s *Store) check(tok, kind string) (*Token, bool) {
	if tok == "" {
		return nil, false
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	_ = s.reloadLocked(false)
	t, ok := s.d.Tokens[hashToken(tok)]
	if !ok || t.Kind != kind || time.Now().After(t.Expires) {
		return nil, false
	}
	cp := *t
	return &cp, true
}

func (s *Store) revokeAll() (int, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	_ = s.reloadLocked(true)
	n := len(s.d.Tokens)
	s.d.Tokens = map[string]*Token{}
	s.d.Clients = map[string]*Client{}
	return n, s.saveLocked()
}

func (s *Store) summary() (clients, access, refresh int) {
	s.mu.Lock()
	defer s.mu.Unlock()
	_ = s.reloadLocked(true)
	now := time.Now()
	used := map[string]bool{}
	for _, t := range s.d.Tokens {
		if now.After(t.Expires) {
			continue
		}
		used[t.ClientID] = true
		if t.Kind == "access" {
			access++
		} else {
			refresh++
		}
	}
	return len(used), access, refresh
}

// ---- Код подключения (rackly-mcp pair) ----

type pairFile struct {
	Hash     string    `json:"hash"`
	Expires  time.Time `json:"expires"`
	Attempts int       `json:"attempts"`
}

const pairAlphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
const maxPairAttempts = 5

func newPairCode(dir string, ttl time.Duration) (string, error) {
	b := make([]byte, 8)
	if _, err := rand.Read(b); err != nil {
		return "", err
	}
	code := make([]byte, 8)
	for i, v := range b {
		code[i] = pairAlphabet[int(v)%len(pairAlphabet)]
	}
	c := string(code[:4]) + "-" + string(code[4:])
	pf := pairFile{Hash: hashToken(normPair(c)), Expires: time.Now().Add(ttl)}
	j, _ := json.Marshal(pf)
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return "", err
	}
	return c, os.WriteFile(filepath.Join(dir, "pair.json"), j, 0o600)
}

func normPair(s string) string {
	s = strings.ToUpper(strings.TrimSpace(s))
	s = strings.ReplaceAll(s, "-", "")
	s = strings.ReplaceAll(s, " ", "")
	return s
}

var pairMu sync.Mutex

var errPairNone = errors.New("нет действующего кода: выполните на сервере rackly-mcp pair")
var errPairWrong = errors.New("неверный код")

// usePairCode проверяет код; верный код одноразовый, после 5 ошибок код сгорает.
func usePairCode(dir, code string) error {
	pairMu.Lock()
	defer pairMu.Unlock()
	p := filepath.Join(dir, "pair.json")
	b, err := os.ReadFile(p)
	if err != nil {
		return errPairNone
	}
	var pf pairFile
	if json.Unmarshal(b, &pf) != nil || time.Now().After(pf.Expires) || pf.Attempts >= maxPairAttempts {
		_ = os.Remove(p)
		return errPairNone
	}
	if subtle.ConstantTimeCompare([]byte(hashToken(normPair(code))), []byte(pf.Hash)) == 1 {
		_ = os.Remove(p)
		return nil
	}
	pf.Attempts++
	if pf.Attempts >= maxPairAttempts {
		_ = os.Remove(p)
	} else {
		j, _ := json.Marshal(pf)
		_ = os.WriteFile(p, j, 0o600)
	}
	return errPairWrong
}
