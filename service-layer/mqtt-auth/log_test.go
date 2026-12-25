package main

import (
	"regexp"
	"strings"
	"testing"
)

func TestLineHasTheFormatOfTheOtherServices(t *testing.T) {
	var out strings.Builder
	newLogger(&out).Warn("Conexão recusada: não cadastrado", "device", "d-1")
	want := regexp.MustCompile(`^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d\.\d{3}[+-]\d\d:\d\d  WARN device=d-1 mqtt-auth : Conexão recusada: não cadastrado\n$`)
	if !want.MatchString(out.String()) {
		t.Fatalf("got %q", out.String())
	}
}

func TestAValueCannotForgeALineOrAField(t *testing.T) {
	var out strings.Builder
	newLogger(&out).Info("topico x\n2026-01-01 ERROR forged", "device", "a user=admin\nb", "err", "c\nd")
	if strings.Count(out.String(), "\n") != 1 || strings.Contains(out.String(), " user=admin") {
		t.Fatalf("got %q", out.String())
	}
}
