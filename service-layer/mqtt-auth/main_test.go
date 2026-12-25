package main

import (
	"os"
	"path/filepath"
	"testing"
)

func TestSecretIsTheContentOfTheFile(t *testing.T) {
	dir := t.TempDir()
	// An editor leaves a line break at the end
	if err := os.WriteFile(filepath.Join(dir, "X"), []byte("s3nha com espaço \n"), 0o600); err != nil {
		t.Fatal(err)
	}
	if got := secret(dir, "X"); got != "s3nha com espaço " {
		t.Fatalf("got %q", got)
	}
}
