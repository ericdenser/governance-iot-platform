package main

import (
	"context"
	"encoding/json"
	"errors"
	"log/slog"
	"net/http"
	"strconv"
	"strings"
	"time"
)

// Platform service accounts with full broker access
var privileged = map[string]bool{"agent-mqtt": true}

// Devices answers whether a client id is a registered, non-revoked device
type Devices interface {
	MayConnect(ctx context.Context, deviceID string) (bool, error)
}

// Tokens validates a broker password (the JWT) and returns its azp
type Tokens interface {
	ClientOf(token string) (string, error)
}

type Server struct {
	tokens  Tokens
	devices Devices
	count   counters
}

// Same contract as mosquitto-go-auth remote mode with json response: 200 + Ok decides, 5xx is an error
type reply struct {
	Ok    bool   `json:"Ok"`
	Error string `json:"Error"`
}

func (s *Server) Routes() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("POST /auth/mqtt-verify", s.verify)
	mux.HandleFunc("POST /auth/mqtt-acl", s.acl)
	mux.HandleFunc("GET /health", func(w http.ResponseWriter, _ *http.Request) { w.Write([]byte("ok")) })
	mux.HandleFunc("GET /metrics", s.count.serve)
	return mux
}

func (s *Server) verify(w http.ResponseWriter, r *http.Request) {
	azp, err := s.tokens.ClientOf(bearer(r))
	if err != nil {
		s.count.verify.denied.Add(1)
		deny(w, "verify", "", err.Error())
		return
	}
	if privileged[azp] {
		s.count.verify.granted.Add(1)
		grant(w)
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 2*time.Second)
	defer cancel()
	ok, err := s.devices.MayConnect(ctx, azp)
	if err != nil {
		s.count.verify.failed.Add(1)
		// unknown answer: the plugin must not cache it as a refusal
		slog.Error("Redis fora do ar, conexão não pode ser conferida", "device", azp, "err", err)
		w.WriteHeader(http.StatusServiceUnavailable)
		json.NewEncoder(w).Encode(reply{Error: "device store unavailable"})
		return
	}
	if !ok {
		s.count.verify.denied.Add(1)
		deny(w, "verify", azp, "device não cadastrado ou revogado")
		return
	}
	s.count.verify.granted.Add(1)
	grant(w)
}

func (s *Server) acl(w http.ResponseWriter, r *http.Request) {
	azp, err := s.tokens.ClientOf(bearer(r))
	if err != nil {
		s.count.acl.denied.Add(1)
		deny(w, "acl", "", err.Error())
		return
	}
	var body struct {
		Topic string          `json:"topic"`
		Acc   json.RawMessage `json:"acc"`
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 4096)).Decode(&body); err != nil {
		s.count.acl.denied.Add(1)
		deny(w, "acl", azp, "pedido ilegível")
		return
	}
	acc, _ := strconv.Atoi(strings.Trim(string(body.Acc), `"`))
	if !allowed(azp, body.Topic, acc) {
		s.count.acl.denied.Add(1)
		deny(w, "acl", azp, body.Topic+" não é deste device")
		return
	}
	s.count.acl.granted.Add(1)
	grant(w)
}

// agent-mqtt: everything. Device: its own status/telemetry/error, and only reads its commands/{id}/...
func allowed(azp, topic string, acc int) bool {
	if topic == "" {
		return false
	}
	if privileged[azp] {
		return true
	}
	switch topic {
	case "status/" + azp, "telemetry/" + azp, "error/" + azp:
		return true
	}
	if topic == "commands/"+azp || strings.HasPrefix(topic, "commands/"+azp+"/") {
		return acc == 1 || acc == 4
	}
	return false
}

func bearer(r *http.Request) string {
	h := strings.TrimSpace(r.Header.Get("Authorization"))
	if len(h) > 7 && strings.EqualFold(h[:7], "Bearer ") {
		return strings.TrimSpace(h[7:])
	}
	return ""
}

func grant(w http.ResponseWriter) {
	json.NewEncoder(w).Encode(reply{Ok: true})
}

// Never logs the token: it is the device's credential
func deny(w http.ResponseWriter, route, azp, reason string) {
	what := "Conexão recusada: "
	if route == "acl" {
		what = "Tópico recusado: "
	}
	slog.Warn(what+reason, "device", azp)
	json.NewEncoder(w).Encode(reply{Error: reason})
}

var errNoToken = errors.New("bearer token missing")
