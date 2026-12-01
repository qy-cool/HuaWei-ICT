//go:build !linux

package middleware

import "os"

// Production nodes run Linux. This handle permits the platform-independent
// ledger and protocol tests to use a temporary directory.
func lockLedger(dir string) (*os.File, error) { return os.Open(dir) }
