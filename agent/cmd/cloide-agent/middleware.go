package main

import (
	"context"
	"encoding/json"
	"fmt"
	"log/slog"
	"path/filepath"

	"cloide/agent/internal/config"
	"cloide/agent/internal/middleware"
	"cloide/agent/internal/wsclient"
)

// openMiddlewareOps enables middleware.ops.v1 when the administrator listed
// instances in the job manifest. A nil manager without error means "not enabled".
func openMiddlewareOps(ctx context.Context, cfg *config.Config, client *wsclient.Client, logger *slog.Logger) (*middleware.Manager, error) {
	loaded, err := middleware.LoadConfig(cfg.JobManifest)
	if err != nil || len(loaded.Items) == 0 {
		return nil, err
	}
	executor := middleware.NewExecutor(loaded.Tools, loaded.Items)
	return middleware.Open(ctx, filepath.Join(loaded.State, "middleware"), cfg.BackendURL, cfg.ServerID,
		executor.Execute, func(ctx context.Context, kind string, body any) error {
			return client.SendMessage(ctx, wsclient.NewMessage(kind, body))
		}, logger)
}

func handleMiddleware(m *middleware.Manager, msg wsclient.AgentMessage) error {
	if msg.Type == "middleware.execute" {
		var req middleware.Request
		if err := json.Unmarshal(msg.Payload, &req); err != nil {
			return err
		}
		return m.Accept(req)
	}
	var ref struct {
		ID string `json:"operation_id"`
	}
	if err := json.Unmarshal(msg.Payload, &ref); err != nil {
		return err
	}
	switch msg.Type {
	case "middleware.result.ack":
		return m.Acknowledge(ref.ID)
	default:
		return fmt.Errorf("unknown middleware message %q", msg.Type)
	}
}
