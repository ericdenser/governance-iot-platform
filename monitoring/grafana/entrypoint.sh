#!/bin/sh
# Passwords from /run/secrets and the kind of login, then Grafana's own start
set -eu
secret() { cat "/run/secrets/$1"; }

# Grafana does not start with an empty token
token=$(secret ALERT_TELEGRAM_BOT_TOKEN)
export ALERT_TELEGRAM_BOT_TOKEN="${token:-nao-configurado}"
HTTPS_PROXY=$(secret OUTBOUND_PROXY)
export HTTPS_PROXY
export GF_SECURITY_ADMIN_PASSWORD__FILE=/run/secrets/GRAFANA_ADMIN_PASSWORD

# With a public address, only administrators of the platform enter, through Keycloak, and the local password opens nothing
if [ -n "${GRAFANA_PUBLIC_URL:-}" ]; then
  export GF_SERVER_ROOT_URL="${GRAFANA_PUBLIC_URL%/}/" GF_SERVER_SERVE_FROM_SUB_PATH=true
  # Other applications of the same domain also have a Grafana
  export GF_AUTH_LOGIN_COOKIE_NAME=governance_grafana GF_SECURITY_COOKIE_SECURE=true
  # Both answer without a login otherwise
  export GF_METRICS_ENABLED=false GF_AUTH_ANONYMOUS_HIDE_VERSION=true
  # Another name: a Keycloak user called admin could not enter next to a local one with the same name
  export GF_SECURITY_ADMIN_USER=conta-local
  if [ "${GRAFANA_LOGIN:-}" = senha ]; then
    # Through an SSH tunnel the browser has no HTTPS
    export GF_SECURITY_COOKIE_SECURE=false
  else
    # The login form alone is not enough: the API would still take the local password
    export GF_AUTH_DISABLE_LOGIN_FORM=true GF_AUTH_BASIC_ENABLED=false
    export GF_AUTH_GENERIC_OAUTH_ENABLED=true GF_AUTH_GENERIC_OAUTH_NAME="Governance IoT"
    export GF_AUTH_GENERIC_OAUTH_CLIENT_ID=grafana GF_AUTH_GENERIC_OAUTH_CLIENT_SECRET__FILE=/run/secrets/GRAFANA_CLIENT_SECRET
    export GF_AUTH_GENERIC_OAUTH_SCOPES="openid profile email" GF_AUTH_GENERIC_OAUTH_USE_PKCE=true
    # The browser goes to the public address; Grafana itself talks to Keycloak inside the network
    export GF_AUTH_GENERIC_OAUTH_AUTH_URL="$KEYCLOAK_ISSUER_URI/protocol/openid-connect/auth"
    export GF_AUTH_GENERIC_OAUTH_TOKEN_URL="$KEYCLOAK_INTERNAL_ISSUER_URI/protocol/openid-connect/token"
    export GF_AUTH_GENERIC_OAUTH_API_URL="$KEYCLOAK_INTERNAL_ISSUER_URI/protocol/openid-connect/userinfo"
    export GF_AUTH_GENERIC_OAUTH_LOGIN_ATTRIBUTE_PATH=preferred_username
    export GF_AUTH_GENERIC_OAUTH_ROLE_ATTRIBUTE_PATH="contains(roles[*], 'ROLE_ADMIN') && 'Admin'"
    export GF_AUTH_GENERIC_OAUTH_ROLE_ATTRIBUTE_STRICT=true
  fi
fi
exec /run.sh
