# Pipeline de CI/CD

GitHub Actions, na branch `alt/oauth2-jwt`: em todo push, em todo pull request para ela e à mão (**Run workflow**).
Hoje é só CI. A publicação das imagens e o deploy na VM ainda não existem (tracejado no diagrama).

```mermaid
flowchart LR
  push([push ou pull request])

  subgraph ci["ci.yml (cerca de 3 min)"]
    changes[changes: o que mudou]
    java[java: testes e SpotBugs]
    go[mqtt-auth: testes e linters]
    spa[spa: ESLint, tipos e build]
    core[firmware-core: core com ASan, UBSan e TSan]
    fw[firmware-build: dois firmwares ESP32-S3]
    infra[infra: workflows, scripts, Dockerfiles e compose]
    ok{{ci-ok}}
    changes --> java & go & spa & core & fw
    java & go & spa & core & fw & infra --> ok
  end

  subgraph sec["security.yml (cerca de 3 min)"]
    codeql[CodeQL]
    semgrep[Semgrep]
    gitleaks[Gitleaks]
    trivy[Trivy]
  end

  subgraph int["integration.yml (cerca de 17 min)"]
    setup[make setup do zero] --> e2e[ponta a ponta] --> mon[telas de log] --> bkp[backup, restauração e ponta a ponta de novo] --> zap[OWASP ZAP] --> img[Trivy nas imagens]
  end

  subgraph cd["CD (a fazer)"]
    ghcr[imagens no GHCR] -.-> vm[deploy na VM]
  end

  push --> changes & infra
  push --> codeql & semgrep & gitleaks & trivy
  push --> setup
  ok -.-> ghcr
  sec -.-> ghcr
  int -.-> ghcr

  classDef todo stroke-dasharray: 5 5
  class ghcr,vm todo
```

- No `ci.yml`, cada serviço só roda quando os arquivos dele mudam; mudança em `.github/` roda tudo.
- O `integration.yml` só roda quando muda algo que a stack usa (serviços, SPA, broker, Keycloak, compose, scripts, testes).
- Um push novo cancela a execução anterior da mesma branch.

## O que reprova

| Workflow | Reprova | Só avisa |
|---|---|---|
| `ci.yml` | Qualquer falha, inclusive corrida entre tasks no core do firmware (TSan) | Nada |
| `security.yml` | Semgrep com ERROR, segredo em qualquer commit do histórico, Dockerfile com HIGH ou CRITICAL, biblioteca com CVE crítica que já tem correção | CodeQL, avisos do Semgrep e as outras bibliotecas, na aba **Security** |
| `integration.yml` | Falha no `make setup`, no ponta a ponta, no monitoramento (telas, números, alertas) ou na volta de um backup, alerta High do ZAP | Vulnerabilidades das imagens, no resumo |

Para proteger a branch, exija o `ci-ok` e os jobs do `security.yml` (o `ci-ok` só cobre o `ci.yml`). Não exija o
`integration.yml`: quando os arquivos dele não mudam ele não roda, e o PR ficaria esperando.

## Ferramentas

| Ferramenta | Para quê |
|---|---|
| JUnit, Mockito, Testcontainers | Testes dos serviços Java, com Postgres, Redis e InfluxDB de verdade |
| SpotBugs + FindSecBugs | Defeitos e falhas de segurança no bytecode Java |
| gofmt, go vet, staticcheck, `go test -race`, govulncheck | Formato, análise, corridas e CVEs do `mqtt-auth` |
| ESLint, vue-tsc, Vite | Lint, tipos e build da SPA |
| ASan, UBSan, TSan | Memória, comportamento indefinido e corridas no core do firmware, contra uma placa simulada |
| ESP-IDF 5.5.4 (imagem `espressif/idf`) | Build dos dois firmwares |
| actionlint, zizmor | Erros e segurança dos próprios workflows |
| shellcheck, hadolint, `docker compose config` | Scripts, Dockerfiles e arquivos compose |
| CodeQL, Semgrep | Análise estática de segurança em Java, TypeScript, Go, C++ e nos workflows |
| Gitleaks | Segredos no histórico inteiro do git |
| Trivy | CVEs das bibliotecas e das imagens, e configuração dos Dockerfiles |
| `tests/e2e/e2e.py`, OWASP ZAP | Plataforma no ar: fluxos completos e varredura ativa com um usuário comum |

## Manutenção

- **Exceções aceitas**, sempre com o motivo: `.github/spotbugs-exclude.xml`, `.trivyignore.yaml`, `.gitleaks.toml`,
  `.semgrepignore`, `.github/codeql.yml` e comentários `nosemgrep` no código.
- **Versões fixas:** actions por SHA e binários por SHA-256. Para atualizar, troque a versão e o SHA juntos.
- **Rota nova no BFF:** inclua em `tests/zap/plan.yaml`.
- **Rodar na sua máquina:** `.github/scripts/lint-infra.sh`, `.github/scripts/trivy-deps.sh` e, em
  `perceptive-layer/mqtt_protobuff`, `SAN=address,undefined JOBS=8 CJSON_DIR=... sh portable/test/run.sh`.
  Ponta a ponta e ZAP: [`tests/README.md`](../../tests/README.md).
