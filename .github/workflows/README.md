# Pipeline de CI/CD

GitHub Actions, na branch `alt/oauth2-jwt`: em todo push, em todo pull request para ela e à mão (**Run workflow**).
O que passa em tudo vira imagem pronta no GitHub. A máquina busca a versão com um comando (`make deploy`); o GitHub não tem acesso a ela.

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
    trivy[Trivy: bibliotecas e Dockerfiles]
    trimg[Trivy: monitoramento e infra]
  end

  subgraph int["integration.yml (cerca de 17 min)"]
    setup[make setup do zero] --> e2e[ponta a ponta] --> mon[telas de log] --> bkp[backup, restauração e ponta a ponta de novo] --> zap[OWASP ZAP] --> img[Trivy nas nossas imagens]
  end

  subgraph cd["publish (no integration.yml)"]
    ghcr[imagens no GHCR] --> vm[make deploy na máquina]
  end

  push --> changes & infra
  push --> codeql & semgrep & gitleaks & trivy & trimg
  push --> setup
  ok --> ghcr
  sec --> ghcr
  int --> ghcr
```

- No `ci.yml`, cada serviço só roda quando os arquivos dele mudaram desde a última execução verde; mudança em `.github/` roda tudo.
- O `integration.yml` só roda quando muda algo que a stack usa (serviços, SPA, broker, Keycloak, compose, scripts, testes).
- Um push novo cancela a execução anterior da mesma branch.

## O que reprova

| Workflow | Reprova | Só avisa |
|---|---|---|
| `ci.yml` | Qualquer falha, inclusive corrida entre tasks no core do firmware (TSan) e migration que a versão anterior não acompanha | Nada |
| `security.yml` | Semgrep com ERROR, segredo em qualquer commit do histórico, Dockerfile com HIGH ou CRITICAL, biblioteca ou imagem do monitoramento com CVE crítica que já tem correção | CodeQL, avisos do Semgrep e as outras bibliotecas, na aba **Security**; imagens dos bancos, Keycloak e MinIO, no resumo |
| `integration.yml` | Falha no `make setup`, no ponta a ponta, no monitoramento (telas, números, alertas) ou na volta de um backup, alerta High do ZAP, CVE crítica com correção nas nossas imagens | As CVEs HIGH delas, no resumo |

Para proteger a branch, exija o `ci-ok` e os jobs do `security.yml` (o `ci-ok` só cobre o `ci.yml`). Não exija o
`integration.yml`: quando os arquivos dele não mudam ele não roda, e o PR ficaria esperando.

## Imagens publicadas

O job `publish` leva para `ghcr.io/ericdenser/governance-iot-platform` as mesmas imagens que passaram nos testes (não
compila de novo), e só com `ci.yml` e `security.yml` verdes no mesmo commit. A versão é o commit, com 7 letras. Push que
não mexe na stack não publica nada: vale a versão anterior. Não há `latest`.

Na máquina: `make version` usa a mais nova, `make version VERSION=abc1234` uma específica (também serve para voltar) e
`make version VERSION=local` volta a compilar. Nenhuma imagem tem senha, endereço ou chave: tudo vem do `.env` e de `secrets/` ao subir.

## Deploy

`make deploy` leva a máquina à versão publicada mais nova; `VERSION=abc1234` escolhe uma. Para no primeiro erro:

1. Confere: nenhum arquivo do projeto alterado, versão com imagens, disco livre e a versão atual funcionando (`make check`).
2. Faz um backup e baixa todas as imagens. Até aqui nada parou.
3. Troca o código e as imagens juntos, cria as senhas novas que faltarem e sobe só o que mudou, um serviço por vez.
4. Confere pelos endereços públicos e, se havia devices enviando, espera os dados voltarem a chegar.
5. Falhou? Volta sozinho para a versão anterior. Os logs dos containers ficam em `.deploy/failed-<versão>/`.

O trabalho segue mesmo que o terminal feche (`tail -f .deploy/last.log`). Se a máquina cair no meio, `make rollback` volta para a
última versão boa. A pasta fica num commit fixo, fora da branch; `git switch alt/oauth2-jwt` volta a ela.

**Banco:** a volta não desfaz mudança de banco. Por isso uma migration só pode **acrescentar**, e o CI reprova `DROP`, `RENAME`,
troca de tipo, coluna obrigatória sem padrão e restrição nova em tabela existente (`.github/scripts/check-migrations.py`). Quando não
houver outro jeito, a migration leva `-- no-rollback: <motivo>`. Nesse caso, e quando muda a imagem do Postgres, Keycloak, InfluxDB
ou MinIO, o `make deploy` só segue com `NO_RETURN=1`, e a volta passa a ser pelo backup (`make restore`).

Publicação que falhou por um teste instável: rode de novo o workflow que falhou e depois o job `publish`.

As imagens são públicas, como o repositório: qualquer máquina baixa sem login.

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
