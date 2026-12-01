package middleware

import (
	"context"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
)

// Executor runs the existing node tools (instance.py / postgres_pitr.py).
// Evidence for a live restore is collected only when those instances answer;
// unit tests inject a stub tool or a fake Execute and never claim a real drill.
type Executor struct {
	tools     string
	instances []Instance
}

func NewExecutor(tools string, instances []Instance) *Executor {
	return &Executor{tools: tools, instances: append([]Instance{}, instances...)}
}

func (e *Executor) Execute(ctx context.Context, req Request) Result {
	inst, err := e.allow(req)
	if err != nil {
		return Result{ID: req.ID, Status: "failed", Output: err.Error()}
	}
	if err := ctx.Err(); err != nil {
		return Result{ID: req.ID, Status: "cancelled", Output: err.Error()}
	}
	instancePy, pitrPy, err := e.scripts()
	if err != nil {
		return Result{ID: req.ID, Status: "failed", Output: err.Error()}
	}
	var cmd *exec.Cmd
	switch {
	case req.Action == "backup" && req.Mode == "logical":
		cmd = exec.CommandContext(ctx, "python3", instancePy, "backup", req.InstancePath, req.ArchivePath)
	case req.Action == "restore" && req.Mode == "logical":
		cmd = exec.CommandContext(ctx, "python3", instancePy, "restore-new", req.TargetPath, req.ArchivePath)
	case req.Action == "backup" && req.Mode == "pitr" && req.PointLabel != "":
		cmd = exec.CommandContext(ctx, "python3", pitrPy, "point", req.InstancePath, req.PointLabel)
	case req.Action == "backup" && req.Mode == "pitr":
		cmd = exec.CommandContext(ctx, "python3", pitrPy, "base", req.InstancePath)
	case req.Action == "restore" && req.Mode == "pitr":
		cmd = exec.CommandContext(ctx, "python3", pitrPy, "restore-new", req.TargetPath, req.ArchivePath, req.BaseID, req.PointName)
	default:
		return Result{ID: req.ID, Status: "failed", Output: "unsupported middleware action"}
	}
	if inst.VaultPath != "" {
		cmd.Env = append(os.Environ(), "CLOIDE_MIDDLEWARE_VAULT="+inst.VaultPath)
	}
	out, err := cmd.CombinedOutput()
	note := strings.TrimSpace(string(out))
	if len(note) > 512 {
		note = note[:512]
	}
	if err != nil {
		if errors.Is(ctx.Err(), context.Canceled) {
			return Result{ID: req.ID, Status: "cancelled", Output: first(note, err.Error())}
		}
		if errors.Is(ctx.Err(), context.DeadlineExceeded) {
			return Result{ID: req.ID, Status: "failed", Output: first(note, "middleware deadline exceeded")}
		}
		return Result{ID: req.ID, Status: "failed", Output: first(note, err.Error())}
	}
	evidence, evErr := collectEvidence(req, note)
	if evErr != nil {
		return Result{ID: req.ID, Status: "failed", Output: evErr.Error()}
	}
	return Result{ID: req.ID, Status: "succeeded", Evidence: evidence, Output: first(note, "ok")}
}

func (e *Executor) allow(req Request) (Instance, error) {
	if err := validateRequest(req); err != nil {
		return Instance{}, err
	}
	for _, inst := range e.instances {
		if inst.InstancePath == req.InstancePath && inst.Kind == req.Kind {
			return inst, nil
		}
	}
	return Instance{}, errors.New("instance is not registered on this node")
}

func (e *Executor) scripts() (string, string, error) {
	instancePy, err := lookScript(e.tools, "instance.py")
	if err != nil {
		return "", "", err
	}
	pitrPy, err := lookScript(e.tools, "postgres_pitr.py")
	if err != nil {
		return "", "", err
	}
	return instancePy, pitrPy, nil
}

func lookScript(tools, name string) (string, error) {
	if tools != "" {
		path := filepath.Join(tools, name)
		if info, err := os.Stat(path); err == nil && !info.IsDir() {
			return path, nil
		}
		return "", fmt.Errorf("middleware tool %s not found under %s", name, tools)
	}
	if path, err := exec.LookPath(name); err == nil {
		return path, nil
	}
	return "", fmt.Errorf("middleware tool %s is not on PATH; set middleware_tools", name)
}

func collectEvidence(req Request, stdout string) (json.RawMessage, error) {
	if req.Action == "backup" {
		return backupEvidence(req, stdout)
	}
	return restoreEvidence(req)
}

func backupEvidence(req Request, stdout string) (json.RawMessage, error) {
	manifest := filepath.Join(req.ArchivePath, "manifest.json")
	if raw, err := os.ReadFile(manifest); err == nil {
		var body map[string]any
		if err := json.Unmarshal(raw, &body); err != nil {
			return nil, fmt.Errorf("backup manifest: %w", err)
		}
		digest, _ := body["sha256"].(string)
		if digest == "" || body["bytes"] == nil {
			return nil, errors.New("backup manifest missing sha256 or bytes")
		}
		return json.Marshal(map[string]any{"sha256": digest, "bytes": body["bytes"]})
	}
	// PITR base/point 把工具标准输出写成收据，满足中控对摘要与字节数的形状要求。
	sum, err := writePitrReceipt(req.ArchivePath, stdout)
	if err != nil {
		return nil, err
	}
	return json.Marshal(sum)
}

func writePitrReceipt(archive, stdout string) (map[string]any, error) {
	if err := os.MkdirAll(archive, 0700); err != nil {
		return nil, err
	}
	payload := []byte(strings.TrimSpace(stdout))
	if len(payload) == 0 {
		payload = []byte("{}")
	}
	path := filepath.Join(archive, "pitr-receipt.json")
	if err := os.WriteFile(path, payload, 0600); err != nil {
		return nil, err
	}
	sum, err := fileSHA256(path)
	if err != nil {
		return nil, err
	}
	info, err := os.Stat(path)
	if err != nil {
		return nil, err
	}
	return map[string]any{"sha256": sum, "bytes": info.Size()}, nil
}

func restoreEvidence(req Request) (json.RawMessage, error) {
	// 真实实例上的订单/TTL/消息核验要等节点工具可以对到服务；本执行器先读约定的核验文件。
	for _, dir := range []string{req.TargetPath, req.ArchivePath} {
		path := filepath.Join(dir, "restore-evidence.json")
		raw, err := os.ReadFile(path)
		if err != nil {
			continue
		}
		if !json.Valid(raw) {
			return nil, errors.New("restore-evidence.json is not valid JSON")
		}
		return raw, nil
	}
	return nil, errors.New("restore evidence unavailable: write restore-evidence.json after a live instance check, or wait for a real middleware drill")
}

func fileSHA256(path string) (string, error) {
	data, err := os.ReadFile(path)
	if err != nil {
		return "", err
	}
	return fmt.Sprintf("%x", sha256.Sum256(data)), nil
}

func first(values ...string) string {
	for _, value := range values {
		if strings.TrimSpace(value) != "" {
			return value
		}
	}
	return ""
}
