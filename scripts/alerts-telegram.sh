#!/usr/bin/env bash
# Connects the alerts to a Telegram bot: checks the token, finds the chat, saves both in .env, sends a test message
set -euo pipefail

ENV_FILE="${1:-.env}"
[ -f "$ENV_FILE" ] || { echo "ERRO: $ENV_FILE não encontrado" >&2; exit 1; }

value_of() { grep -E "^$1=" "$ENV_FILE" | tail -1 | cut -d= -f2- || true; }

# Same file and permissions; the value never goes in a process argument
save() {
  local new
  new=$(NAME="$1" VALUE="$2" awk 'BEGIN { n = ENVIRON["NAME"]; v = ENVIRON["VALUE"] }
    index($0, n "=") == 1 { if (!done) print n "=" v; done = 1; next } { print }
    END { if (!done) print n "=" v }' "$ENV_FILE")
  printf '%s\n' "$new" > "$ENV_FILE"
}

proxy=$(value_of ALERT_HTTPS_PROXY)
[ -z "$proxy" ] || export https_proxy="$proxy"

# The address holds the token, so curl reads it from its input
api() {
  local method=$1
  shift
  curl -sS --max-time 20 -K - "$@" <<< "url = \"https://api.telegram.org/bot$token/$method\""
}

token=$(value_of ALERT_TELEGRAM_BOT_TOKEN)
if [ -z "$token" ]; then
  echo "1. No Telegram, abra o @BotFather, mande /newbot e siga as perguntas. Ele devolve um token."
  read -rsp "   Cole o token aqui (não aparece na tela): " token
  echo
fi
[[ "$token" =~ ^[0-9]+:[A-Za-z0-9_-]+$ ]] || { echo "ERRO: isso não parece um token do BotFather" >&2; exit 1; }

bot=$(api getMe | python3 -I -c 'import json, sys; r = json.load(sys.stdin); print(r["result"]["username"] if r.get("ok") else "")')
[ -n "$bot" ] || { echo "ERRO: o Telegram recusou o token (ALERT_TELEGRAM_BOT_TOKEN)" >&2; exit 1; }

echo "2. Mande uma mensagem qualquer para https://t.me/$bot"
echo "   Para avisar um grupo: ponha o bot no grupo e escreva /start lá."
echo "   Esperando por até 3 minutos..."
chat=""
for _ in $(seq 60); do
  found=$(api getUpdates | python3 -I -c '
import json, sys
chats = [m["chat"] for u in json.load(sys.stdin).get("result", []) for m in [u.get("message") or u.get("my_chat_member")] if m]
if chats:
    c = chats[-1]
    name = c.get("title") or " ".join(filter(None, [c.get("first_name"), c.get("last_name")])) or "sem nome"
    print(c["id"], "".join(ch for ch in name if ch.isprintable()))')
  if [ -n "$found" ]; then
    # anyone can write to a bot: the person confirms who will get the alerts
    read -rp "   Mandar os alertas para \"${found#* }\"? [s/N] " answer
    [[ "$answer" =~ ^[sS] ]] || { echo "Nada foi mudado. Escreva para o bot pelo chat certo e rode de novo."; exit 1; }
    chat=${found%% *}
    break
  fi
  sleep 3
done
[ -n "$chat" ] || { echo "ERRO: nenhuma mensagem chegou ao bot" >&2; exit 1; }

sent=$(api sendMessage --data-urlencode "chat_id=$chat" --data-urlencode "text=Governance IoT: os alertas vão chegar aqui.")
[[ "$sent" == *'"ok":true'* || "$sent" == *'"ok": true'* ]] || { echo "ERRO: o Telegram não entregou a mensagem de teste" >&2; exit 1; }
save ALERT_TELEGRAM_BOT_TOKEN "$token"
save ALERT_TELEGRAM_CHAT_ID "$chat"
echo "OK: mensagem de teste enviada, dados salvos no .env"
