package middleware

import (
	"context"
	"encoding/json"
	"os"
	"path/filepath"
	"testing"
)

func TestExecutorRejectsUnregisteredInstance(t *testing.T) {
	exec := NewExecutor("", []Instance{{Kind: "postgres", InstancePath: "/srv/cloide/orders-pg"}})
	result := exec.Execute(context.Background(), Request{
		ID: testOperationID, Project: 50, Action: "backup", Kind: "postgres", Mode: "logical",
		InstancePath: "/srv/cloide/other-pg", ArchivePath: "/mnt/backup/x",
		Deadline: "2026-12-01T11:00:00Z",
	})
	if result.Status != "failed" || result.Output != "instance is not registered on this node" {
		t.Fatalf("unexpected rejection %+v", result)
	}
}

func TestExecutorBackupReadsManifestAndRestoreUsesEvidenceFile(t *testing.T) {
	root := t.TempDir()
	tools := filepath.Join(root, "tools")
	if err := os.Mkdir(tools, 0700); err != nil {
		t.Fatal(err)
	}
	script := `#!/usr/bin/env python3
import json, pathlib, sys
cmd, directory = sys.argv[1], pathlib.Path(sys.argv[2])
if cmd == "backup":
    dest = pathlib.Path(sys.argv[3])
    dest.mkdir(parents=True, exist_ok=True)
    (dest / "manifest.json").write_text(json.dumps({"sha256": "a"*64, "bytes": 2048}))
elif cmd == "restore-new":
    pathlib.Path(directory).mkdir(parents=True, exist_ok=True)
    (pathlib.Path(directory) / "restore-evidence.json").write_text(json.dumps({
        "sourceWritable": True, "sourceOrders": [301, 302], "restoredOrders": [301],
        "excludedOrders": [302], "pointName": "after_payment", "replayedLsn": "0/40071E0"
    }))
`
	for _, name := range []string{"instance.py", "postgres_pitr.py"} {
		path := filepath.Join(tools, name)
		if err := os.WriteFile(path, []byte(script), 0700); err != nil {
			t.Fatal(err)
		}
	}
	instance := filepath.Join(root, "orders-pg")
	archive := filepath.Join(root, "archive")
	target := filepath.Join(root, "verify")
	if err := os.Mkdir(instance, 0700); err != nil {
		t.Fatal(err)
	}
	exec := NewExecutor(tools, []Instance{{Kind: "postgres", InstancePath: instance}})
	backup := exec.Execute(context.Background(), Request{
		ID: testOperationID, Project: 50, Action: "backup", Kind: "postgres", Mode: "logical",
		InstancePath: instance, ArchivePath: archive, Deadline: "2026-12-01T11:00:00Z",
	})
	if backup.Status != "succeeded" {
		t.Fatalf("backup failed: %+v", backup)
	}
	var evidence map[string]any
	if err := json.Unmarshal(backup.Evidence, &evidence); err != nil {
		t.Fatal(err)
	}
	if evidence["bytes"] != float64(2048) {
		t.Fatalf("backup evidence = %v", evidence)
	}
	restore := exec.Execute(context.Background(), Request{
		ID: "8aff7ee7-b9b1-44b0-89a3-a4e4a1a080cc", Project: 50, Action: "restore", Kind: "postgres", Mode: "logical",
		InstancePath: instance, ArchivePath: archive, TargetPath: target, Deadline: "2026-12-01T11:00:00Z",
	})
	if restore.Status != "succeeded" {
		t.Fatalf("restore failed: %+v", restore)
	}
	if err := json.Unmarshal(restore.Evidence, &evidence); err != nil {
		t.Fatal(err)
	}
	if evidence["sourceWritable"] != true {
		t.Fatalf("restore evidence = %v", evidence)
	}
}
