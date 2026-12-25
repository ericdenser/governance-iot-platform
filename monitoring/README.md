# Tela de logs

Todos os logs da plataforma num lugar só, guardados por 30 dias, mesmo quando um container é recriado.
É opcional: a plataforma funciona igual sem ela.

```bash
make monitoring-up      # http://localhost:3300, usuário admin, senha em GRAFANA_ADMIN_PASSWORD no .env
make monitoring-down    # para; os logs guardados ficam
```

A porta só abre nesta máquina. De outra: `ssh -L 3300:127.0.0.1:3300 usuario@maquina` e abra `http://localhost:3300`.

## As três telas

| Tela | Para quê |
|---|---|
| **Visão geral** (abre primeiro) | Está tudo certo? Um quadro por serviço (verde, laranja, vermelho), erros, avisos, leituras recebidas e gravadas, backups |
| **Seguir um pedido ou device** | Onde deu problema? Cole o código do erro que apareceu na tela, ou o id do device, e leia o caminho do começo ao fim em todos os serviços |
| **Fluxos** | Um quadro por assunto: comandos, OTA, provisionamento, eventos e erros dos devices, login e acesso, telemetria |

Em qualquer linha de log: clique nela e em **Abrir o caminho inteiro** (o pedido) ou **Abrir tudo deste device**.

## Como ler uma linha

    2026-12-25T10:32:07.114-03:00  WARN trace=9f3a1c0b77de user=ana device=5b1e... cmd=REBOOT CommandRecord : Comando REBOOT sem resposta em 60s (pedido=9f3a1c0b77de)

| Nível | Significa |
|---|---|
| `INFO` | Funcionou, ou a pessoa errou (senha curta, item que não existe) |
| `WARN` | Algo foi recusado, ou falhou em um device |
| `ERROR` | Uma parte da plataforma falhou |

O device responde a um comando em outra mensagem, com outro `trace`. Por isso a linha do fim traz `pedido=`, o código de quem pediu.

## O que roda

| Container | Papel |
|---|---|
| `iot-monitoring-grafana` | As telas |
| `iot-monitoring-loki` | Guarda os logs (volume `loki_data`) |
| `iot-monitoring-alloy` | Lê a saída dos containers da plataforma, e só deles |
| `iot-monitoring-docker-proxy` | Única peça com acesso ao Docker, só leitura, numa rede sem internet |
| `iot-monitoring-stack-watch` | Anota o estado de cada container uma vez por minuto |

As telas ficam em `grafana/dashboards/*.json`. Mudou o arquivo, o Grafana recarrega sozinho; pela tela não dá para salvar.
Container novo na plataforma: incluir o nome em `alloy/config.alloy` e em `stack-watch/stack-watch.sh`.
