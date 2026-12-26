#!/usr/bin/env bash
# scripts/deploy.sh and the migration rule, on a throwaway repository with a fake docker and a fake make: nothing real is touched
set -euo pipefail
cd "$(dirname "$0")/../.."
SRC=$PWD
TMP=$(mktemp -d); trap 'rm -rf "$TMP"' EXIT
fails=0
ok() { if [ "$2" = "$3" ]; then echo "ok    $1"; else echo "FALHA $1: veio '$2', esperado '$3'"; fails=$((fails + 1)); fi; }
has() { if grep -qF -- "$2" "$TMP/out"; then echo "ok    $1"; else echo "FALHA $1: não achei '$2' em:"; tail -25 "$TMP/out"; fails=$((fails + 1)); fi; }

# ---- the migration rule
rule() { printf '%s\n' "$2" > "$TMP/V99__x.sql"; if .github/scripts/check-migrations.py "$TMP/V99__x.sql" >/dev/null; then ok "$1" passa "$3"; else ok "$1" reprova "$3"; fi; }
rule "coluna nova opcional" "ALTER TABLE a ADD COLUMN b text;" passa
rule "coluna obrigatória com padrão" "ALTER TABLE a ADD b int NOT NULL DEFAULT 0, ADD COLUMN c numeric(10,2);" passa
rule "coluna obrigatória sem padrão" "ALTER TABLE a ADD COLUMN c int, ADD COLUMN b int NOT NULL;" reprova
rule "apagar coluna" "alter table if exists public.a drop b;" reprova
rule "apagar tabela" "DROP TABLE a;" reprova
rule "renomear" "ALTER TABLE a RENAME COLUMN b TO c;" reprova
rule "tornar obrigatória" "ALTER TABLE a ALTER COLUMN b SET NOT NULL;" reprova
rule "aumentar um texto" "ALTER TABLE a ALTER COLUMN b TYPE varchar(900);" passa
rule "trocar o tipo" "ALTER TABLE a ALTER COLUMN b TYPE bigint USING b::bigint;" reprova
rule "restrição em tabela antiga" "ALTER TABLE a ADD CONSTRAINT u UNIQUE (b);" reprova
rule "restrição em tabela nova" "CREATE TABLE a (b int NOT NULL); ALTER TABLE a ADD CONSTRAINT u UNIQUE (b); CREATE UNIQUE INDEX i ON a (b);" passa
rule "palavra dentro de texto ou comentário" "-- DROP TABLE a; it's fine
UPDATE a SET b = 'DROP TABLE c; RENAME';" passa
rule "comando montado na hora" "DO \$\$ BEGIN EXECUTE format('DROP TABLE %I', 'a'); END \$\$;" reprova
rule "exceção declarada" "-- no-rollback: the column held a wrong unit
ALTER TABLE a DROP COLUMN b;" passa
rule "exceção sem motivo" "-- no-rollback:
ALTER TABLE a DROP COLUMN b;" reprova

# ---- make check behind Cloudflare
python3 tests/deploy/identification.py || fails=$((fails + 1))

# ---- the fake machine: "published" lists the images of the registry, "local" the ones already here, "calls" what ran
mkdir "$TMP/bin" "$TMP/m"
export M=$TMP/m
cat > "$TMP/bin/docker" <<'FAKE'
#!/usr/bin/env bash
case "$1 $2" in
  "inspect -f") echo true ;;
  "info -f") echo / ;;
  "manifest inspect") grep -qx "${3##*:}" "$M/published" ;;
  "image inspect") grep -qx "$3" "$M/local" ;;
  "pull -q") [ ! -e "$M/no-network" ] || exit 1; echo "pull $3" >> "$M/calls"; echo "$3" >> "$M/local" ;;
  # Numbers that always grow, unless the version is a mute one
  "exec govapi") [ ! -e "$M/devices" ] || echo 'gov_devices{state="online"} 1.0' ;;
  "exec agent-mqtt") grep -q mute code || echo "gov_messages_total{kind=\"telemetry\"} $(($(date +%s%N) / 1000000 - 1700000000000)).0" ;;
  "exec datalogger") grep -q lost code || echo "gov_readings_total{result=\"written\"} $(($(date +%s%N) / 1000000 - 1700000000000)).0" ;;
  # One container of this installation and one of another project of the same machine
  "ps -a") case "$*" in
      *'{{.Label'*) printf '%s\tours\n%s\ttheirs\n' "$PWD/application-layer/spa" "$PWD-other/x" ;;
      *) printf 'ours\ntheirs\n' ;;
    esac ;;
  "logs --tail") echo "log of $4" ;;
  "images --format") cat "$M/local" ;;
  "rmi "*) echo "rmi $2" >> "$M/calls"; sed -i "\#^$2\$#d" "$M/local" ;;
  "compose --env-file")
    file=$5; [ -f "$file" ] || exit 1
    case "$*" in
      *"config --images") v=$(sed -n 's/^IMAGE_VERSION=//p' "$3"); r=$(sed -n 's/^IMAGE_REPO=//p' "$3")
        sed -n "s#^IMAGE #${r:+$r/}#p" "$file" | sed "s#VERSION#${v:-local}#" ;;
      *"config --format json") sed -n 's/^JSON //p' "$file" | sed "s#ROOT#$PWD#" ;;
      *"rm -sf"*) echo "rm ${*: -1}" >> "$M/calls" ;;
    esac ;;
esac
FAKE
cat > "$TMP/bin/make" <<'FAKE'
#!/usr/bin/env bash
v=$(sed -n 's/^IMAGE_VERSION=//p' .env)
echo "$2 code=$(cat code) images=${v:-local}" >> "$M/calls"
[ ! -e "$M/slow-$2" ] || sleep 3
! grep -qx "$2" "$M/fail" 2>/dev/null || exit 1
[ "$2" != up ] || ! grep -q broken code || exit 1
FAKE
chmod +x "$TMP/bin/"*
export PATH="$TMP/bin:$PATH" IMAGE_REPO=reg/p DEPLOY_DATA_WAIT_S=4 GIT_CONFIG_GLOBAL=/dev/null
export GIT_AUTHOR_NAME=t GIT_AUTHOR_EMAIL=t@t GIT_COMMITTER_NAME=t GIT_COMMITTER_EMAIL=t@t

git init -q --bare "$TMP/origin.git"; git init -q -b alt/oauth2-jwt "$TMP/dev"
cd "$TMP/dev"; git remote add origin "$TMP/origin.git"
mkdir -p scripts tests/deploy brokers service-layer/x/src/main/resources/db/migration application-layer/spa
cp "$SRC/scripts/deploy.sh" scripts/
printf '#!/bin/sh\n' > scripts/secrets.sh; chmod +x scripts/secrets.sh; echo a > scripts/keycloak-hardening.sh
printf '.env\n/.deploy/\n' > .gitignore
# Fails when the code says so, or the machine as a whole
printf 'import os,sys\nsys.exit("bad-check" in open("code").read() or os.path.exists(os.environ["M"] + "/sick"))\n' > tests/deploy/check.py
JSON='JSON {"services":{"broker":{"image":"b","volumes":[{"type":"bind","source":"ROOT/brokers"}]},"postgres":{"image":"pg:1"}}}'
printf 'IMAGE iot-broker:9\n%s\n' "$JSON" > docker-compose.yml
printf 'IMAGE iot-spa:VERSION\nJSON {"services":{"spa":{"image":"s"}}}\n' > application-layer/spa/docker-compose.yml
echo a > brokers/conf
release() { echo "$1" > code; git add -A; git commit -qm "$1"; git push -q origin alt/oauth2-jwt; git rev-parse --short=7 HEAD | tee -a "$M/published"; }
v1=$(release one)
git clone -q -b alt/oauth2-jwt "$TMP/origin.git" "$TMP/vm"
printf 'HOST_IP=x\nDATALOGGER_CONTAINER_NAME=datalogger\nIMAGE_REPO=reg/p\nIMAGE_VERSION=%s' "$v1" > "$TMP/vm/.env"
printf 'reg/p/iot-spa:%s\nreg/p/iot-broker:9\n' "$v1" > "$M/local"
run() { : > "$M/calls"; if (cd "$TMP/vm" && scripts/deploy.sh "$@") > "$TMP/out" 2>&1; then rc=0; else rc=$?; fi; }
now() { echo "$(cat "$TMP/vm/code") $(sed -n 's/^IMAGE_VERSION=//p' "$TMP/vm/.env")"; }
calls() { sed 's/ .*//' "$M/calls" | xargs; }

# ---- going forward and back
run deploy; ok "já na mais nova: não faz nada" "$rc $(calls)" "0 "
echo b > brokers/conf; v2=$(release two)
run deploy
ok "vai para a mais nova" "$rc $(now)" "0 two $v2"
ok "ordem dos passos" "$(calls)" "backup pull init-secrets rm up"
ok "quem lê um arquivo que mudou é recriado" "$(grep '^rm ' "$M/calls")" "rm broker"
ok "o backup é antes da troca" "$(grep '^backup' "$M/calls")" "backup code=one images=$v1"
echo c > scripts/keycloak-hardening.sh; v3=$(release three)
run deploy
ok "hardening só quando ele mudou" "$rc $(calls)" "0 backup pull init-secrets up keycloak-hardening rmi"
ok "apaga as imagens antigas e guarda a anterior" "$(sort "$M/local" | xargs)" "$(printf 'reg/p/iot-broker:9\nreg/p/iot-spa:%s\nreg/p/iot-spa:%s\n' "$v2" "$v3" | sort | xargs)"
touch "$M/no-network"
run rollback; ok "volta sem internet e sem backup" "$rc $(now) $(calls)" "0 two $v2 init-secrets up"
run rollback; ok "voltar de novo vai para a que estava" "$rc $(now)" "0 three $v3"
rm "$M/no-network"

# ---- what stops before anything changes
v4=$(release four)
echo x >> "$TMP/vm/code"; run deploy; has "arquivo alterado na máquina" "code"; git -C "$TMP/vm" checkout -q -- code
ok "e nada roda" "$rc $(calls)" "1 "
run deploy 1234567; has "commit que não existe" "não existe"
run deploy 'x; rm -rf /'; has "versão que não é commit" "não serve"
touch "$M/sick"; run deploy; has "stack já ruim" "FORCE=1"; ok "e nada roda" "$(calls)" ""; rm "$M/sick"
DEPLOY_MIN_GB=99999999 run deploy; has "disco cheio" "GB livres"
touch "$M/no-network"; run deploy; ok "queda da rede ao baixar não troca nada" "$rc $(now)" "1 three $v3"; rm "$M/no-network"
echo backup > "$M/fail"; run deploy; ok "sem backup não troca nada" "$rc $(now)" "1 three $v3"; rm "$M/fail"
(cd "$TMP/dev" && echo nodocs > code && git commit -qam docs && git push -q origin alt/oauth2-jwt)
run deploy "$(git -C "$TMP/dev" rev-parse HEAD)"; has "commit sem imagem" "não tem imagens publicadas"
run deploy; ok "sem número, a mais nova com imagem" "$rc $(now)" "0 four $v4"

# ---- a bad version comes back by itself
v5=$(release broken); run deploy
ok "não sobe: volta sozinho" "$rc $(now)" "1 four $v4"; has "e avisa" "NÃO entrou"
ok "guarda os logs" "$([ -d "$TMP/vm/.deploy/failed-$v5" ] && echo sim)" sim
ok "só dos nossos containers, a máquina é compartilhada" "$(ls "$TMP/vm/.deploy/failed-$v5")" ours.log
release bad-check >/dev/null; run deploy
ok "sobe mas não passa na conferência: volta sozinho" "$rc $(now)" "1 four $v4"
release fine >/dev/null; touch "$M/devices"
run deploy "$v4"; run deploy; ok "com devices enviando" "$rc $(sed -n '/dados voltaram/p' "$TMP/out" | xargs)" "0 ok os dados voltaram a chegar"
fine=$(now)
for bad in mute lost; do release $bad >/dev/null; run deploy; ok "devices online e nada chega ($bad): volta sozinho" "$rc $(now)" "1 $fine"; done

# ---- versions the older one cannot follow
(cd "$TMP/dev" && printf -- '-- no-rollback: old unit was wrong\nDROP TABLE a;\n' > service-layer/x/src/main/resources/db/migration/V15__x.sql)
v7=$(release oneway); run deploy; has "migration sem volta pede confirmação" "V15__x.sql"; ok "e nada roda" "$rc $(calls)" "1 "
NO_RETURN=1 run deploy; ok "com NO_RETURN=1 vai" "$rc $(now)" "0 oneway $v7"
run rollback; has "e o rollback também avisa" "V15__x.sql"
sed -i 's/pg:1/pg:2/' "$TMP/dev/docker-compose.yml"; release newpg-broken >/dev/null
run deploy; has "imagem de banco nova pede confirmação" "imagem com dados que muda: pg:2"
NO_RETURN=1 run deploy; has "se falhar, não volta por cima do banco" "Não volto sozinho"
ok "fica onde parou, à espera" "$rc $(cut -d' ' -f1 "$TMP/vm/code")" "1 newpg-broken"
NO_RETURN=1 run rollback; ok "rollback sai de uma troca que parou no meio" "$rc $(now)" "0 oneway $v7"

# ---- the machine or the terminal goes away in the middle
sed -i 's/pg:2/pg:1/' "$TMP/dev/docker-compose.yml"; v9=$(release nine); touch "$M/slow-up"; : > "$M/calls"
(cd "$TMP/vm" && exec setsid scripts/deploy.sh deploy) > "$TMP/out" 2>&1 & pid=$!
for _ in $(seq 100); do ! grep -q '^up' "$M/calls" || break; sleep 0.1; done
run_log=$(cd "$TMP/vm" && scripts/deploy.sh deploy 2>&1 || true)
ok "dois ao mesmo tempo não" "$(grep -c 'em andamento' <<<"$run_log")" 1
kill -HUP -- "-$pid"; wait "$pid" 2>/dev/null || true
for _ in $(seq 100); do [ -e "$TMP/vm/.deploy/running" ] || break; sleep 0.1; done
ok "a sessão SSH cai e o deploy termina" "$(now) $(cut -d' ' -f2 "$TMP/vm/.deploy/current")" "nine $v9 $v9"
sleep 0.3; release ten >/dev/null; : > "$M/calls"
(cd "$TMP/vm" && exec setsid scripts/deploy.sh deploy) > "$TMP/out" 2>&1 & pid=$!
for _ in $(seq 100); do ! grep -q '^up' "$M/calls" || break; sleep 0.1; done
pkill -KILL -f "$TMP/vm/scripts/deploy.sh --go" || true; wait "$pid" 2>/dev/null || true; rm "$M/slow-up"; sleep 3
ok "queda de energia: a última boa fica anotada" "$(cut -d' ' -f2 "$TMP/vm/.deploy/running")" "$v9"
run rollback; ok "e o rollback volta para ela" "$rc $(now)" "0 nine $v9"
ok "nenhuma cópia temporária sobra" "$(git -C "$TMP/vm" worktree list | wc -l)" 1

if [ $fails -eq 0 ]; then echo "TUDO CERTO"; else echo "$fails falha(s)"; exit 1; fi
