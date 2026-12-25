package main

import (
	"context"
	"io"
	"log/slog"
	"strings"
	"sync"
	"time"
)

// lineHandler writes the same line format as the Java services: time, level, device, service, message
type lineHandler struct {
	mu  *sync.Mutex
	out io.Writer
}

func newLogger(out io.Writer) *slog.Logger {
	return slog.New(&lineHandler{mu: &sync.Mutex{}, out: out})
}

// A line break in a value would let a client forge a log line
var oneLine = strings.NewReplacer("\r", " ", "\n", " ")

func (h *lineHandler) Handle(_ context.Context, r slog.Record) error {
	device, extra := "", ""
	r.Attrs(func(a slog.Attr) bool {
		if a.Key == "device" {
			// a space would let an id pass for another field
			if v := strings.ReplaceAll(oneLine.Replace(a.Value.String()), " ", "_"); v != "" {
				device = "device=" + v + " "
			}
		} else {
			extra += ", " + a.Key + "=" + oneLine.Replace(a.Value.String())
		}
		return true
	})
	level := r.Level.String()
	h.mu.Lock()
	defer h.mu.Unlock()
	_, err := io.WriteString(h.out, r.Time.In(time.Local).Format("2006-01-02T15:04:05.000-07:00")+" "+
		strings.Repeat(" ", max(0, 5-len(level)))+level+" "+device+"mqtt-auth : "+oneLine.Replace(r.Message)+extra+"\n")
	return err
}

func (h *lineHandler) Enabled(_ context.Context, l slog.Level) bool { return l >= slog.LevelInfo }
func (h *lineHandler) WithAttrs([]slog.Attr) slog.Handler           { return h }
func (h *lineHandler) WithGroup(string) slog.Handler                { return h }
