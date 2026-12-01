package middleware

import (
	"context"
	"encoding/json"
	"io"
	"log/slog"
	"os"
	"path/filepath"
	"testing"
	"time"
)

const testOperationID = "8aff7ee7-b9b1-44b0-89a3-a4e4a1a080bb"

func envelope() Request {
	return Request{
		ID: testOperationID, Project: 50, Action: "restore", Kind: "postgres", Mode: "pitr",
		InstancePath: "/srv/cloide/orders-pg", ArchivePath: "/mnt/backup/pg-wal",
		TargetPath: "/srv/cloide/orders-pg-verify", BaseID: "base-1", PointName: "after_payment",
		Deadline: time.Now().UTC().Add(time.Hour).Format(time.RFC3339),
	}
}

func openTest(t *testing.T, dir string, run Execute, send Send) *Manager {
	t.Helper()
	m, err := Open(context.Background(), dir, "wss://control.example", 2, run, send,
		slog.New(slog.NewTextHandler(io.Discard, nil)))
	if err != nil {
		t.Fatal(err)
	}
	return m
}

func TestAcceptRunsOnceAndReplaysLostReceipt(t *testing.T) {
	dir := t.TempDir()
	results := make(chan Result, 4)
	var runCalls int
	run := func(ctx context.Context, req Request) Result {
		runCalls++
		return Result{ID: req.ID, Status: "succeeded", Evidence: json.RawMessage(`{"sourceWritable":true}`), Output: "checked"}
	}
	m := openTest(t, dir, run, func(ctx context.Context, kind string, body any) error {
		if result, ok := body.(Result); ok {
			results <- result
		}
		return nil
	})
	defer m.Close()
	m.Start()
	req := envelope()
	if err := m.Accept(req); err != nil {
		t.Fatal(err)
	}
	select {
	case result := <-results:
		if result.Status != "succeeded" || runCalls != 1 {
			t.Fatalf("unexpected first result %+v calls=%d", result, runCalls)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("result not delivered")
	}
	// 丢回执：同一作业再送达只回放终态，不第二次调用工具。
	if err := m.Accept(req); err != nil {
		t.Fatal(err)
	}
	select {
	case result := <-results:
		if result.Status != "succeeded" || result.Output != "checked" {
			t.Fatalf("replay returned %+v", result)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("replay not delivered")
	}
	if runCalls != 1 {
		t.Fatalf("expected single execution, got %d", runCalls)
	}
	conflict := req
	conflict.PointName = "after_shipping"
	if err := m.Accept(conflict); err == nil {
		t.Fatal("expected conflict for same ID with different inputs")
	}
}

func TestRestartWithoutResultReportsUncertain(t *testing.T) {
	dir := t.TempDir()
	req := envelope()
	ledger := recordDirectory(dir, "wss://control.example", 2)
	if err := os.MkdirAll(ledger, 0700); err != nil {
		t.Fatal(err)
	}
	if err := saveRecord(ledger, record{Request: req}); err != nil {
		t.Fatal(err)
	}
	pending := make(chan Result, 1)
	m := openTest(t, dir, nil, func(ctx context.Context, kind string, body any) error {
		if result, ok := body.(Result); ok {
			pending <- result
		}
		return nil
	})
	defer m.Close()
	m.Start()
	m.Wake()
	select {
	case result := <-pending:
		if result.Status != "uncertain" {
			t.Fatalf("expected uncertain replay, got %+v", result)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("uncertain replay not delivered")
	}
}

func TestLoadConfigAbsentListDisablesProtocol(t *testing.T) {
	path := filepath.Join(t.TempDir(), "jobs.json")
	if err := os.WriteFile(path, []byte(`{"state_directory":"/var/lib/cloide/jobs","sync_root":"/var/lib/cloide/sync"}`), 0600); err != nil {
		t.Fatal(err)
	}
	cfg, err := LoadConfig(path)
	if err != nil || len(cfg.Items) != 0 {
		t.Fatalf("LoadConfig = %+v, %v", cfg, err)
	}
}
