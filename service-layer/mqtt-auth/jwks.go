package main

import (
	"crypto/rsa"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"log/slog"
	"math/big"
	"net/http"
	"sync"
	"time"

	"github.com/golang-jwt/jwt/v5"
)

// JWKS keeps the realm's public keys in memory; a fetch failure keeps the old keys
type JWKS struct {
	url        string
	minRefresh time.Duration
	client     *http.Client

	mu        sync.Mutex
	keys      map[string]*rsa.PublicKey
	lastFetch time.Time
}

func NewJWKS(url string, minRefresh time.Duration) *JWKS {
	return &JWKS{url: url, minRefresh: minRefresh, client: &http.Client{Timeout: 5 * time.Second}, keys: map[string]*rsa.PublicKey{}}
}

// Key is a jwt.Keyfunc: known kid from memory, unknown kid triggers a fetch (at most once per minRefresh)
func (k *JWKS) Key(t *jwt.Token) (any, error) {
	kid, _ := t.Header["kid"].(string)
	k.mu.Lock()
	defer k.mu.Unlock()
	if key, ok := k.keys[kid]; ok {
		return key, nil
	}
	if time.Since(k.lastFetch) >= k.minRefresh {
		k.lastFetch = time.Now()
		if err := k.fetchLocked(); err != nil {
			slog.Warn("Keycloak fora do ar, seguem as chaves já conhecidas", "err", err)
		}
	}
	if key, ok := k.keys[kid]; ok {
		return key, nil
	}
	return nil, fmt.Errorf("unknown signing key %q", kid)
}

// Refresh loads the keys now (startup); failure is fine, the first token retries
func (k *JWKS) Refresh() error {
	k.mu.Lock()
	defer k.mu.Unlock()
	k.lastFetch = time.Now()
	return k.fetchLocked()
}

func (k *JWKS) fetchLocked() error {
	resp, err := k.client.Get(k.url)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return fmt.Errorf("JWKS status %d", resp.StatusCode)
	}
	var set struct {
		Keys []struct {
			Kid string `json:"kid"`
			Kty string `json:"kty"`
			Use string `json:"use"`
			N   string `json:"n"`
			E   string `json:"e"`
		} `json:"keys"`
	}
	if err := json.NewDecoder(http.MaxBytesReader(nil, resp.Body, 1<<20)).Decode(&set); err != nil {
		return err
	}
	keys := map[string]*rsa.PublicKey{}
	for _, j := range set.Keys {
		if j.Kty != "RSA" || (j.Use != "" && j.Use != "sig") {
			continue
		}
		n, err1 := base64.RawURLEncoding.DecodeString(j.N)
		e, err2 := base64.RawURLEncoding.DecodeString(j.E)
		if err1 != nil || err2 != nil {
			continue
		}
		keys[j.Kid] = &rsa.PublicKey{N: new(big.Int).SetBytes(n), E: int(new(big.Int).SetBytes(e).Int64())}
	}
	if len(keys) == 0 {
		return errors.New("JWKS without RSA signing keys")
	}
	k.keys = keys
	return nil
}

// Verifier checks a Keycloak access token: RS256, realm issuer, expiry (60 s skew like Spring), typ Bearer
type Verifier struct {
	parser *jwt.Parser
	keys   *JWKS
}

func NewVerifier(keys *JWKS, issuer string) *Verifier {
	return &Verifier{keys: keys, parser: jwt.NewParser(
		jwt.WithValidMethods([]string{"RS256"}),
		jwt.WithIssuer(issuer),
		jwt.WithExpirationRequired(),
		jwt.WithLeeway(60*time.Second),
	)}
}

func (v *Verifier) ClientOf(token string) (string, error) {
	if token == "" {
		return "", errNoToken
	}
	claims := jwt.MapClaims{}
	if _, err := v.parser.ParseWithClaims(token, claims, v.keys.Key); err != nil {
		return "", err
	}
	if typ, _ := claims["typ"].(string); typ != "Bearer" {
		return "", errors.New("only access tokens are accepted")
	}
	azp, _ := claims["azp"].(string)
	if azp == "" {
		return "", errors.New("azp claim missing")
	}
	return azp, nil
}
