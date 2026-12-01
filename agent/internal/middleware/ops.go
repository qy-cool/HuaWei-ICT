// Package middleware implements the node side of middleware.ops.v1:
// durable accept/execute/result for backup and restore jobs. The ledger is
// separate from repository tests and source syncs. A lost acknowledgement
// replays the recorded result and never runs the tools a second time.
package middleware

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"log/slog"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"sync"
	"time"
)

type Execute func(context.Context, Request) Result
type Send func(context.Context, string, any) error

var ErrLedgerCorrupt = errors.New("middleware ledger corrupted")

var operationID = regexp.MustCompile(`^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$`)

type Instance struct {
	Kind         string `json:"kind"`
	InstancePath string `json:"instance_path"`
	VaultPath    string `json:"vault_path,omitempty"`
}

type Request struct {
	ID           string `json:"operation_id"`
	Project      int64  `json:"project_id"`
	Action       string `json:"action"`
	Kind         string `json:"kind"`
	Mode         string `json:"mode"`
	InstancePath string `json:"instance_path"`
	ArchivePath  string `json:"archive_path"`
	TargetPath   string `json:"target_path,omitempty"`
	PointLabel   string `json:"point_label,omitempty"`
	BaseID       string `json:"base_id,omitempty"`
	PointName    string `json:"point_name,omitempty"`
	Deadline     string `json:"deadline"`
}

type Result struct {
	ID       string          `json:"operation_id"`
	Status   string          `json:"status"`
	Evidence json.RawMessage `json:"evidence,omitempty"`
	Output   string          `json:"output"`
}

type record struct {
	Request Request `json:"request"`
	Result  *Result `json:"result,omitempty"`
	Acked   bool    `json:"acknowledged,omitempty"`
}

type Config struct {
	State string
	Tools string
	Items []Instance
}

// LoadConfig reads middleware entries from the administrator-owned job
// manifest. An absent list disables the protocol without touching jobs.
func LoadConfig(path string) (Config, error) {
	var empty Config
	file, err := os.Open(path)
	if err != nil {
		return empty, err
	}
	defer file.Close()
	var cfg struct {
		State string     `json:"state_directory"`
		Tools string     `json:"middleware_tools"`
		Items []Instance `json:"middleware"`
	}
	if err := json.NewDecoder(file).Decode(&cfg); err != nil {
		return empty, err
	}
	if len(cfg.Items) == 0 {
		return empty, nil
	}
	if !cleanAbs(cfg.State) {
		return empty, errors.New("state_directory must be a clean absolute path")
	}
	if cfg.Tools != "" && !cleanAbs(cfg.Tools) {
		return empty, errors.New("middleware_tools must be a clean absolute path")
	}
	return Config{State: cfg.State, Tools: cfg.Tools, Items: cfg.Items}, nil
}

func cleanAbs(p string) bool {
	return filepath.IsAbs(p) && filepath.Clean(p) == p && p != "/"
}

type Manager struct {
	dir     string
	lock    *os.File
	logger  *slog.Logger
	execute Execute
	send    Send
	ctx     context.Context
	stop    context.CancelFunc
	wake    chan struct{}
	wg      sync.WaitGroup
	mu      sync.Mutex
	active  string
	cancel  context.CancelFunc
	pending map[string]record
	unsaved *record
}

func Open(ctx context.Context, base, backend string, server int64, execute Execute, send Send, logger *slog.Logger) (*Manager, error) {
	dir := recordDirectory(base, backend, server)
	if err := os.MkdirAll(dir, 0700); err != nil {
		return nil, err
	}
	lock, err := lockLedger(dir)
	if err != nil {
		return nil, fmt.Errorf("lock middleware ledger: %w", err)
	}
	child, stop := context.WithCancel(ctx)
	m := &Manager{dir: dir, lock: lock, ctx: child, stop: stop, logger: logger, execute: execute, send: send,
		wake: make(chan struct{}, 1), pending: make(map[string]record)}
	if err = m.recover(); err != nil {
		stop()
		lock.Close()
		return nil, err
	}
	return m, nil
}

func (m *Manager) recover() error {
	entries, err := os.ReadDir(m.dir)
	if err != nil {
		return err
	}
	corrupt := false
	for _, entry := range entries {
		if filepath.Ext(entry.Name()) != ".json" {
			continue
		}
		id := strings.TrimSuffix(entry.Name(), ".json")
		if !operationID.MatchString(id) {
			m.logger.Error("middleware ledger corrupt entry skipped", "file", entry.Name())
			corrupt = true
			continue
		}
		r, err := readRecord(m.dir, id)
		if err != nil {
			m.logger.Error("middleware ledger corrupt record skipped", "operation_id", id, "error", err)
			corrupt = true
			continue
		}
		if r.Result == nil {
			r.Result = &Result{ID: id, Status: "uncertain", Output: "agent restarted before the middleware result was durably recorded"}
			if err = saveRecord(m.dir, r); err != nil {
				m.logger.Error("middleware ledger uncertain rewrite failed", "operation_id", id, "error", err)
				corrupt = true
				continue
			}
		}
		if !r.Acked {
			m.pending[id] = r
		}
	}
	if corrupt {
		return fmt.Errorf("%w: %s", ErrLedgerCorrupt, m.dir)
	}
	return nil
}

func (m *Manager) Start() {
	m.wg.Add(1)
	go func() {
		defer m.wg.Done()
		ticker := time.NewTicker(5 * time.Second)
		defer ticker.Stop()
		for {
			select {
			case <-m.ctx.Done():
				return
			case <-m.wake:
			case <-ticker.C:
			}
			m.poll()
		}
	}()
}

func (m *Manager) Wake() {
	select {
	case m.wake <- struct{}{}:
	default:
	}
}

func (m *Manager) Close() {
	m.mu.Lock()
	m.stop()
	m.mu.Unlock()
	m.wg.Wait()
	m.lock.Close()
}

func (m *Manager) emit(kind string, payload any) error {
	ctx, cancel := context.WithTimeout(m.ctx, 2*time.Second)
	defer cancel()
	return m.send(ctx, kind, payload)
}

func (m *Manager) poll() {
	m.mu.Lock()
	if r := m.unsaved; r != nil {
		if err := saveRecord(m.dir, *r); err != nil {
			m.mu.Unlock()
			m.logger.Error("middleware ledger write failed", "error", err)
			return
		}
		m.pending[r.Request.ID] = *r
		m.unsaved = nil
	}
	results := make([]Result, 0, len(m.pending))
	for _, r := range m.pending {
		results = append(results, *r.Result)
	}
	m.mu.Unlock()
	if err := m.emit("middleware.ready", map[string]int{"protocol_version": 1}); err != nil {
		m.logger.Debug("middleware poll deferred", "error", err)
		return
	}
	for _, result := range results {
		if m.emit("middleware.result", result) != nil {
			return
		}
	}
}

func (m *Manager) Accept(req Request) error {
	if err := validateRequest(req); err != nil {
		return err
	}
	deadline, err := time.Parse(time.RFC3339, req.Deadline)
	if err != nil {
		return fmt.Errorf("invalid middleware deadline: %w", err)
	}
	m.mu.Lock()
	if err := m.ctx.Err(); err != nil {
		m.mu.Unlock()
		return err
	}
	r, err := readRecord(m.dir, req.ID)
	switch {
	case err == nil:
		m.mu.Unlock()
		if r.Request.Project != 0 && r.Request != req {
			return errors.New("operation ID already bound to different inputs")
		}
		if r.Result != nil {
			return m.emit("middleware.result", *r.Result)
		}
		return m.emit("middleware.accepted", map[string]string{"operation_id": req.ID})
	case !errors.Is(err, os.ErrNotExist):
		m.mu.Unlock()
		return err
	case m.active != "" || m.unsaved != nil:
		m.mu.Unlock()
		return errors.New("another middleware operation is running or awaiting durable result")
	}
	remaining := time.Until(deadline)
	if remaining <= 0 {
		r = record{Request: req, Result: &Result{ID: req.ID, Status: "cancelled", Output: "dispatch deadline expired"}}
		if err = saveRecord(m.dir, r); err == nil {
			m.pending[req.ID] = r
		}
		m.mu.Unlock()
		m.Wake()
		return err
	}
	if err = saveRecord(m.dir, record{Request: req}); err != nil {
		m.mu.Unlock()
		return err
	}
	ctx, cancel := context.WithCancel(m.ctx)
	m.active, m.cancel = req.ID, cancel
	m.wg.Add(1)
	m.mu.Unlock()
	go func() {
		defer m.wg.Done()
		defer cancel()
		if err := m.emit("middleware.accepted", map[string]string{"operation_id": req.ID}); err != nil {
			m.logger.Debug("middleware acceptance delivery deferred", "operation_id", req.ID)
		}
		result := m.execute(ctx, req)
		if result.ID == "" {
			result.ID = req.ID
		}
		r := record{Request: req, Result: &result}
		m.mu.Lock()
		m.active, m.cancel = "", nil
		if err := saveRecord(m.dir, r); err != nil {
			m.unsaved = &r
			m.logger.Error("middleware result pending disk retry", "operation_id", req.ID, "error", err)
		} else {
			m.pending[req.ID] = r
		}
		m.mu.Unlock()
		m.Wake()
	}()
	return nil
}

func (m *Manager) Acknowledge(id string) error {
	if !operationID.MatchString(id) {
		return errors.New("invalid acknowledgement operation ID")
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	r, ok := m.pending[id]
	if !ok {
		return nil
	}
	r.Acked = true
	if err := saveRecord(m.dir, r); err != nil {
		return err
	}
	delete(m.pending, id)
	return nil
}

func validateRequest(req Request) error {
	if !operationID.MatchString(req.ID) || req.Project <= 0 || !cleanAbs(req.InstancePath) || !cleanAbs(req.ArchivePath) {
		return errors.New("invalid middleware request")
	}
	if req.Action != "backup" && req.Action != "restore" {
		return errors.New("invalid middleware request")
	}
	switch req.Kind {
	case "postgres", "redis-persistent", "redis-cache", "rabbitmq":
	default:
		return errors.New("invalid middleware request")
	}
	if req.Mode != "logical" && req.Mode != "pitr" {
		return errors.New("invalid middleware request")
	}
	if req.Mode == "pitr" && req.Kind != "postgres" {
		return errors.New("invalid middleware request")
	}
	if req.Action == "restore" && (!cleanAbs(req.TargetPath) || req.TargetPath == req.InstancePath) {
		return errors.New("invalid middleware request")
	}
	if req.Action == "backup" && req.TargetPath != "" {
		return errors.New("invalid middleware request")
	}
	return nil
}
