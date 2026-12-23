# Testes da stack inteira e esteira de CI

Os testes de cada serviço ficam no próprio serviço. Aqui ficam os que precisam da plataforma no ar.

## Ponta a ponta (`e2e/e2e.py`)

Login pelo navegador (Keycloak, cookie de sessão, CSRF), upload de firmware, ativação de um device, telemetria por MQTT
lida de volta pelo gráfico, tempo real, comando de ida e volta, isolamento entre duas fazendas, rotas de admin,
o que o broker recusa e revogação.

```bash
pip install paho-mqtt==2.1.0
python3 tests/e2e/e2e.py            # lê o .env da raiz
```

Cria usuários, grupos, firmware e devices com nome `e2e-*` e não apaga: use numa stack descartável.

## OWASP ZAP (`zap/`)

Varredura ativa com a sessão de um usuário comum de fazenda, só com GET. As rotas ficam listadas em `zap/plan.yaml`, porque as
telas são JavaScript e o spider não as acha: rota nova no BFF entra ali.

```bash
python3 tests/e2e/e2e.py --zap-session zap.env
tests/zap/run.sh zap.env zap-out    # relatório em zap-out/zap.html
```

## Workflows (`.github/workflows/`)

| Workflow | O que roda | O que reprova |
|---|---|---|
| `ci.yml` | Testes e SpotBugs + FindSecBugs dos 6 serviços Java; `mqtt-auth` (gofmt, vet, staticcheck, testes com `-race`, govulncheck); SPA (ESLint, tipos, build); core do firmware normal, com ASan + UBSan e com TSan; build dos dois firmwares; actionlint, zizmor, shellcheck, hadolint e `docker compose config` | Qualquer falha. As corridas do TSan só aparecem no resumo |
| `security.yml` | CodeQL, Semgrep, Gitleaks no histórico inteiro, Trivy nas bibliotecas e nos Dockerfiles | Semgrep com ERROR, segredo no histórico, Dockerfile com HIGH, biblioteca com CVE crítica que já tem correção. CodeQL e o resto das bibliotecas vão para a aba Security |
| `integration.yml` | `make setup` do zero, ponta a ponta, ZAP, Trivy nas imagens | Falha no ponta a ponta ou alerta High do ZAP |

- No `ci.yml`, cada serviço só roda quando os arquivos dele mudam; mudança em `.github/` roda tudo. Para exigir o CI num
  PR, marque só o check `ci-ok`.
- Exceções aceitas, cada uma com o motivo: `.github/spotbugs-exclude.xml`, `.trivyignore.yaml`, `.gitleaks.toml`, `.semgrepignore`.
- Ferramentas e actions têm versão fixa, com SHA. Para atualizar uma, troque a versão e o SHA juntos.
- Rodar igual na sua máquina: `.github/scripts/lint-infra.sh`, `.github/scripts/trivy-deps.sh` e, no core,
  `SAN=address,undefined JOBS=8 CJSON_DIR=... sh portable/test/run.sh`.
