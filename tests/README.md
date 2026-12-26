# Testes da stack inteira

Os testes de cada serviço ficam no próprio serviço. Aqui ficam os que precisam da plataforma no ar.

## Ponta a ponta (`e2e/e2e.py`)

Login pelo navegador (Keycloak, cookie de sessão, CSRF), upload de firmware, ativação de um device, telemetria por MQTT
lida de volta pelo gráfico, tempo real, comando de ida e volta, isolamento entre duas fazendas, rotas de admin,
o que o broker recusa e revogação.

```bash
pip install paho-mqtt==2.1.0
python3 tests/e2e/e2e.py            # lê o .env e a pasta secrets/ da raiz
```

Os endereços são os públicos do `.env`: atrás de um proxy HTTPS ele também confere o que o proxy deve deixar fechado, o segundo
fator dos administradores e o login do Grafana. Com o segundo fator ligado, rode `make keycloak-reset-otp USUARIO=admin` antes de repetir.

Cria usuários, grupos, firmware e devices com nome `e2e-*` e não apaga: use numa stack descartável.

## Senhas (`secrets/run.sh`)

O `scripts/secrets.sh` em pastas descartáveis: instalação nova, `.env` antigo com senhas dentro, valores diferentes nos dois
lugares. Confere também que o `make setup` não troca um endereço já escolhido. Não usa Docker nem toca no `.env` real.

## Chave do MinIO (`minio/run.sh`)

O `scripts/init_minio.sh` num MinIO descartável: a chave dos serviços só alcança os objetos do bucket dela, a troca
(`make minio-rotate-key`) invalida a antiga e nenhuma senha aparece na saída.

## Deploy (`deploy/`)

- `run.sh`: o `scripts/deploy.sh` e a regra das migrations, com repositório, `docker` e `make` de mentira. Ida, volta, versão
  quebrada, falta de rede, sessão SSH caída e queda no meio. Não toca em nada real.
- `check.py` (`make check`): confere uma instalação de verdade pelos endereços públicos, sem entrar com usuário nem criar nada. É o
  que o `make deploy` usa antes e depois da troca.

## OWASP ZAP (`zap/`)

Varredura ativa com a sessão de um usuário comum de fazenda, só com GET. As rotas ficam listadas em `zap/plan.yaml`, porque as
telas são JavaScript e o spider não as acha: rota nova no BFF entra ali.

```bash
python3 tests/e2e/e2e.py --zap-session zap.env
tests/zap/run.sh zap.env zap-out    # relatório em zap-out/zap.html
```

## Esteira de CI

Diagrama, ferramentas e o que cada workflow reprova: [`.github/workflows/README.md`](../.github/workflows/README.md).
