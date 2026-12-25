package main

import (
	"crypto/rand"
	"crypto/rsa"
	"encoding/base64"
	"encoding/json"
	"io"
	"math/big"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/alicebob/miniredis/v2"
	"github.com/golang-jwt/jwt/v5"
	"github.com/redis/go-redis/v9"
)

const issuer = "http://keycloak.test/realms/IOT-REALM"
const device = "11111111-1111-1111-1111-111111111111"
const other = "22222222-2222-2222-2222-222222222222"

type fixture struct {
	key    *rsa.PrivateKey
	jwks   *httptest.Server
	redis  *miniredis.Miniredis
	server *httptest.Server
}

// what Prometheus reads
func (f *fixture) metrics(t *testing.T) string {
	t.Helper()
	resp, err := http.Get(f.server.URL + "/metrics")
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	body, _ := io.ReadAll(resp.Body)
	return string(body)
}

func newFixture(t *testing.T) *fixture {
	t.Helper()
	key, err := rsa.GenerateKey(rand.Reader, 2048)
	if err != nil {
		t.Fatal(err)
	}
	f := &fixture{key: key}
	f.jwks = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		n := base64.RawURLEncoding.EncodeToString(key.N.Bytes())
		e := base64.RawURLEncoding.EncodeToString(big.NewInt(int64(key.E)).Bytes())
		json.NewEncoder(w).Encode(map[string]any{"keys": []map[string]string{
			{"kid": "k1", "kty": "RSA", "alg": "RS256", "use": "sig", "n": n, "e": e},
			{"kid": "enc", "kty": "RSA", "alg": "RSA-OAEP", "use": "enc", "n": n, "e": e},
		}})
	}))
	f.redis = miniredis.RunT(t)
	f.redis.HSet("access:device:"+device, "revoked", "false", "name", "d")
	f.redis.HSet("access:device:"+other, "revoked", "true")
	rdb := redis.NewClient(&redis.Options{Addr: f.redis.Addr(), MaxRetries: -1, DialTimeout: 200 * time.Millisecond})
	s := &Server{tokens: NewVerifier(NewJWKS(f.jwks.URL, 10*time.Second), issuer), devices: &RedisDevices{rdb: rdb}}
	f.server = httptest.NewServer(s.Routes())
	t.Cleanup(func() { f.server.Close(); f.jwks.Close() })
	return f
}

func (f *fixture) token(t *testing.T, claims jwt.MapClaims) string {
	t.Helper()
	base := jwt.MapClaims{"iss": issuer, "azp": device, "typ": "Bearer",
		"exp": time.Now().Add(5 * time.Minute).Unix(), "iat": time.Now().Unix()}
	for k, v := range claims {
		if v == nil {
			delete(base, k)
		} else {
			base[k] = v
		}
	}
	tok := jwt.NewWithClaims(jwt.SigningMethodRS256, base)
	tok.Header["kid"] = "k1"
	s, err := tok.SignedString(f.key)
	if err != nil {
		t.Fatal(err)
	}
	return s
}

type answer struct {
	status int
	Ok     bool
	Error  string
}

func (f *fixture) post(t *testing.T, path, token string, body map[string]any) answer {
	t.Helper()
	b, _ := json.Marshal(body)
	req, _ := http.NewRequest(http.MethodPost, f.server.URL+path, strings.NewReader(string(b)))
	req.Header.Set("Content-Type", "application/json")
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	a := answer{status: resp.StatusCode}
	json.NewDecoder(resp.Body).Decode(&a)
	return a
}

func (f *fixture) verify(t *testing.T, token string) answer {
	return f.post(t, "/auth/mqtt-verify", token, map[string]any{})
}

func expect(t *testing.T, a answer, ok bool) {
	t.Helper()
	if a.status != http.StatusOK || a.Ok != ok {
		t.Fatalf("expected 200 ok=%v, got %d ok=%v error=%q", ok, a.status, a.Ok, a.Error)
	}
}

func TestRegisteredDeviceConnects(t *testing.T) {
	f := newFixture(t)
	expect(t, f.verify(t, f.token(t, nil)), true)
}

func TestAgentConnects(t *testing.T) {
	f := newFixture(t)
	expect(t, f.verify(t, f.token(t, jwt.MapClaims{"azp": "agent-mqtt"})), true)
}

func TestRevokedDeviceIsRefused(t *testing.T) {
	f := newFixture(t)
	expect(t, f.verify(t, f.token(t, jwt.MapClaims{"azp": other})), false)
}

func TestUnknownClientIsRefused(t *testing.T) {
	f := newFixture(t)
	expect(t, f.verify(t, f.token(t, jwt.MapClaims{"azp": "33333333-3333-3333-3333-333333333333"})), false)
}

func TestInvalidTokensAreRefused(t *testing.T) {
	f := newFixture(t)
	other, _ := rsa.GenerateKey(rand.Reader, 2048)
	forged := jwt.NewWithClaims(jwt.SigningMethodRS256, jwt.MapClaims{"iss": issuer, "azp": device, "typ": "Bearer",
		"exp": time.Now().Add(time.Minute).Unix()})
	forged.Header["kid"] = "k1"
	forgedStr, _ := forged.SignedString(other)
	hmac, _ := jwt.NewWithClaims(jwt.SigningMethodHS256, jwt.MapClaims{"iss": issuer, "azp": device, "typ": "Bearer",
		"exp": time.Now().Add(time.Minute).Unix()}).SignedString([]byte("secret"))
	cases := map[string]string{
		"no token":       "",
		"garbage":        "abc.def.ghi",
		"expired":        f.token(t, jwt.MapClaims{"exp": time.Now().Add(-5 * time.Minute).Unix()}),
		"no expiry":      f.token(t, jwt.MapClaims{"exp": nil}),
		"other issuer":   f.token(t, jwt.MapClaims{"iss": "http://evil/realms/IOT-REALM"}),
		"id token":       f.token(t, jwt.MapClaims{"typ": "ID"}),
		"no azp":         f.token(t, jwt.MapClaims{"azp": nil}),
		"wrong key":      forgedStr,
		"hmac signature": hmac,
	}
	for name, tok := range cases {
		t.Run(name, func(t *testing.T) { expect(t, f.verify(t, tok), false) })
	}
}

// Redis down: the plugin must see an error (5xx), not a "bad credentials" answer
func TestRedisDownIsAnErrorNotARefusal(t *testing.T) {
	f := newFixture(t)
	tok := f.token(t, nil)
	f.redis.Close()
	if a := f.verify(t, tok); a.status < 500 {
		t.Fatalf("expected 5xx, got %d ok=%v", a.status, a.Ok)
	}
}

// Keycloak down after the keys were fetched once: devices keep connecting
func TestKeycloakDownKeepsTheCachedKeys(t *testing.T) {
	f := newFixture(t)
	expect(t, f.verify(t, f.token(t, nil)), true)
	f.jwks.Close()
	expect(t, f.verify(t, f.token(t, nil)), true)
}

func TestAclRules(t *testing.T) {
	cases := []struct {
		azp, topic string
		acc        int
		want       bool
	}{
		{"agent-mqtt", "telemetry/" + device, 1, true},
		{"agent-mqtt", "commands/" + device + "/ota", 2, true},
		{device, "telemetry/" + device, 2, true},
		{device, "status/" + device, 2, true},
		{device, "error/" + device, 2, true},
		{device, "commands/" + device + "/ota", 4, true},
		{device, "commands/" + device + "/ota", 1, true},
		{device, "commands/" + device, 4, true},
		{device, "commands/" + device + "/ota", 2, false},
		{device, "telemetry/" + other, 2, false},
		{device, "commands/" + other + "/ota", 4, false},
		{device, "telemetry/" + device + "/x", 2, false},
		{device, "#", 4, false},
		{device, "", 2, false},
	}
	for _, c := range cases {
		if got := allowed(c.azp, c.topic, c.acc); got != c.want {
			t.Errorf("allowed(%s, %s, %d) = %v, want %v", c.azp, c.topic, c.acc, got, c.want)
		}
	}
}

func TestAclEndpointUsesTheTokensClient(t *testing.T) {
	f := newFixture(t)
	tok := f.token(t, nil)
	expect(t, f.post(t, "/auth/mqtt-acl", tok, map[string]any{"topic": "telemetry/" + device, "acc": 2, "clientid": device}), true)
	expect(t, f.post(t, "/auth/mqtt-acl", tok, map[string]any{"topic": "telemetry/" + other, "acc": 2, "clientid": device}), false)
	expect(t, f.post(t, "/auth/mqtt-acl", "", map[string]any{"topic": "telemetry/" + device, "acc": 2}), false)
}

// ACL never touches Redis: open connections keep publishing while it is down
func TestAclWorksWithRedisDown(t *testing.T) {
	f := newFixture(t)
	tok := f.token(t, nil)
	f.redis.Close()
	expect(t, f.post(t, "/auth/mqtt-acl", tok, map[string]any{"topic": "telemetry/" + device, "acc": 2}), true)
}

func TestMetricsCountEveryAnswer(t *testing.T) {
	f := newFixture(t)
	ask := func(route, token string) {
		req, _ := http.NewRequest("POST", f.server.URL+route, strings.NewReader(`{"topic":"telemetry/x","acc":2}`))
		req.Header.Set("Authorization", "Bearer "+token)
		resp, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		resp.Body.Close()
	}
	ask("/auth/mqtt-verify", f.token(t, nil))
	ask("/auth/mqtt-verify", "garbage")
	ask("/auth/mqtt-verify", "garbage")
	ask("/auth/mqtt-acl", f.token(t, nil))
	f.redis.Close()
	ask("/auth/mqtt-verify", f.token(t, nil))

	got := f.metrics(t)
	for _, line := range []string{
		`gov_mqtt_auth_total{check="verify",result="granted"} 1`,
		`gov_mqtt_auth_total{check="verify",result="denied"} 2`,
		`gov_mqtt_auth_total{check="verify",result="error"} 1`,
		`gov_mqtt_auth_total{check="acl",result="granted"} 0`,
		`gov_mqtt_auth_total{check="acl",result="denied"} 1`,
	} {
		if !strings.Contains(got, line+"\n") {
			t.Errorf("missing %s in:\n%s", line, got)
		}
	}
}
