package main

import (
	"context"
	"log/slog"
	"net/http"
	"os"
	"os/signal"
	"path/filepath"
	"strings"
	"syscall"
	"time"

	"github.com/redis/go-redis/v9"
)

// Broker authentication for mosquitto-go-auth (remote JWT mode), kept out of the govApi
func main() {
	if len(os.Args) > 1 && os.Args[1] == "healthcheck" {
		healthcheck()
		return
	}
	slog.SetDefault(newLogger(os.Stdout))

	issuer := must("KEYCLOAK_ISSUER_URI")
	internal := strings.TrimRight(env("KEYCLOAK_INTERNAL_ISSUER_URI", issuer), "/")
	keys := NewJWKS(internal+"/protocol/openid-connect/certs", 10*time.Second)
	if err := keys.Refresh(); err != nil {
		slog.Warn("Keycloak ainda não respondeu, nova tentativa no primeiro token", "err", err)
	}

	rdb := redis.NewClient(&redis.Options{
		Addr:         env("REDIS_STREAMS_HOST", "redis-streams") + ":" + env("REDIS_STREAMS_PORT", "6379"),
		Password:     secret("/run/secrets", "REDIS_STREAMS_PASSWORD"),
		DialTimeout:  2 * time.Second,
		ReadTimeout:  time.Second,
		WriteTimeout: time.Second,
	})

	srv := &http.Server{
		Addr:              ":" + env("PORT", "8093"),
		Handler:           (&Server{tokens: NewVerifier(keys, issuer), devices: &RedisDevices{rdb: rdb}}).Routes(),
		ReadHeaderTimeout: 5 * time.Second,
		ReadTimeout:       10 * time.Second,
		WriteTimeout:      10 * time.Second,
		// longer than the plugin's 90 s client idle timeout: the client drops idle keep-alives, never us mid-reuse
		IdleTimeout:    120 * time.Second,
		MaxHeaderBytes: 16 << 10,
	}
	go func() {
		slog.Info("No ar em " + srv.Addr)
		if err := srv.ListenAndServe(); err != nil && err != http.ErrServerClosed {
			slog.Error("Servidor parou", "err", err)
			os.Exit(1)
		}
	}()

	stop := make(chan os.Signal, 1)
	signal.Notify(stop, syscall.SIGINT, syscall.SIGTERM)
	<-stop
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	srv.Shutdown(ctx)
}

// The image has no shell or curl: the binary checks itself
func healthcheck() {
	c := &http.Client{Timeout: 2 * time.Second}
	resp, err := c.Get("http://127.0.0.1:" + env("PORT", "8093") + "/health")
	if err != nil || resp.StatusCode != http.StatusOK {
		os.Exit(1)
	}
}

func env(key, def string) string {
	if v := os.Getenv(key); v != "" {
		return v
	}
	return def
}

// Compose hands the password as a file; an environment variable would show in docker inspect
func secret(dir, name string) string {
	b, err := os.ReadFile(filepath.Join(dir, name))
	if err != nil {
		slog.Error("Falta o arquivo de senha " + name)
		os.Exit(1)
	}
	return strings.TrimRight(string(b), "\r\n")
}

func must(key string) string {
	v := os.Getenv(key)
	if v == "" {
		slog.Error("Falta a variável " + key)
		os.Exit(1)
	}
	return v
}
