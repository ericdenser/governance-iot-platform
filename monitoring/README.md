# Logs, números e alertas

Os logs da plataforma num lugar só (30 dias), os números de cada serviço (90 dias) e um aviso quando algo para.
É opcional: a plataforma funciona igual sem ela.

```bash
make monitoring-up      # http://localhost:3300, usuário admin; senha: scripts/secrets.sh get GRAFANA_ADMIN_PASSWORD
make monitoring-down    # para; o que já foi guardado fica
make alerts-telegram    # liga os alertas a um bot do Telegram
```

A porta só abre nesta máquina. De outra: `ssh -L 3300:127.0.0.1:3300 usuario@maquina` e abra `http://localhost:3300`.

**Aberto na internet:** com `GRAFANA_PUBLIC_URL` no `.env` (e `make keycloak-hardening` antes do `make monitoring-up`), entra quem é
administrador da plataforma, com o login do Keycloak. A senha local deixa de valer, `/metrics` fecha e a versão some. O endereço
precisa ser HTTPS, e o proxy na frente repassa para a porta do Grafana mantendo o caminho. Com o Keycloak fora do ar, os alertas do
Telegram continuam; para olhar as telas, `GRAFANA_LOGIN=senha` no `.env`, `make monitoring-up` e o túnel acima, com o usuário `conta-local` e o caminho do endereço
público (`http://localhost:3300/governance/grafana/`).

Se este Grafana já foi usado com a senha local, a conta `admin` dele impede a entrada do `admin` do Keycloak: antes de ligar o
endereço público, apague o volume `governance-monitoring_grafana_data`. Telas e alertas vêm do repositório; só os silêncios se perdem.

## As telas

| Tela | Para quê |
|---|---|
| **Visão geral** (abre primeiro) | Está tudo certo? Um quadro por serviço (verde, laranja, vermelho), erros, avisos, leituras recebidas e gravadas, backups |
| **Seguir um pedido ou device** | Onde deu problema? Cole o código do erro que apareceu na tela, ou o id do device, e leia o caminho do começo ao fim em todos os serviços |
| **Fluxos** | Um quadro por assunto: comandos, OTA, provisionamento, eventos e erros dos devices, login e acesso, telemetria |
| **Frota** | Quantos devices estão online, mensagens por minuto, erros por tipo, comandos por hora |
| **Plataforma** | Alertas ativos, atraso das mensagens, tempo de resposta, memória, disco |

Em qualquer linha de log: clique nela e em **Abrir o caminho inteiro** (o pedido) ou **Abrir tudo deste device**.

## Como ler uma linha

    2026-12-25T10:32:07.114-03:00  WARN trace=9f3a1c0b77de user=ana device=5b1e... cmd=REBOOT CommandRecord : Comando REBOOT sem resposta em 60s (pedido=9f3a1c0b77de)

| Nível | Significa |
|---|---|
| `INFO` | Funcionou, ou a pessoa errou (senha curta, item que não existe) |
| `WARN` | Algo foi recusado, ou falhou em um device |
| `ERROR` | Uma parte da plataforma falhou |

O device responde a um comando em outra mensagem, com outro `trace`. Por isso a linha do fim traz `pedido=`, o código de quem pediu.

## Alertas

São dez, de propósito: alerta demais deixa de ser lido.

| Alerta | Dispara quando |
|---|---|
| Serviço parado | O container não roda há mais de 2 minutos |
| Serviço com problema | Roda, mas reprova no teste de saúde há mais de 5 minutos |
| Backup | Atrasado ou reprovado no teste há mais de 10 minutos |
| Fila dos streams | Uma mensagem de device espera há mais de 5 minutos (InfluxDB fora, serviço travado) |
| Fila de eventos | Um evento não chega ao govApi há mais de 10 minutos |
| Queda em massa | Mais de 30% dos devices que estavam online ficaram offline (só com 5 ou mais) |
| Disco | O disco dos dados do Docker passou de 80% |
| Disco do backup | O disco da `BACKUP_DIR` passou de 80% (só quando é outro disco) |
| Device sem leituras | Um device está há mais de 30 minutos sem leitura nova, mesmo conectado. Um aviso por device |
| Monitoramento sem dados | O próprio monitoramento parou de receber dados |

Tudo que quebra junto vem numa mensagem só; ela se repete a cada 12 horas enquanto durar, e outra avisa quando resolve. O de device sem leituras vem separado,
um por device, e se repete uma vez por dia. Com o govApi fora do ar ele guarda o último estado: não acusa o device nem diz que voltou.

**Silenciar um device em manutenção:** no Grafana, **Alertas**, **Silêncios**, **Criar silêncio**, com o prazo e o rótulo
`device` = id do device. Um device que nunca mandou leitura, ou foi revogado, não gera aviso. Produto que dorme mais de
25 minutos entre leituras precisa ficar silenciado.

**Ligar ao Telegram** (gratuito): `make alerts-telegram`. O comando pede o token que o @BotFather dá, espera você escrever para o bot (ou para o grupo onde ele está), pergunta se é aquele chat e manda um teste. Sem isso os alertas aparecem só na tela **Plataforma**. Máquina que só sai por proxy: grave o endereço dele em `secrets/OUTBOUND_PROXY`.

`make down` também dispara "Serviço parado": para parar tudo de propósito, rode `make monitoring-down` antes.

**Limite:** o monitoramento roda na mesma máquina que a plataforma. Se ela desligar ou ficar sem internet, ninguém avisa. Cobrir isso exige algo de fora.

## O que roda

| Container | Papel |
|---|---|
| `iot-monitoring-grafana` | As telas e os alertas |
| `iot-monitoring-prometheus` | Lê os números de cada serviço a cada 30 s (volume `prometheus_data`, até 5 GB) |
| `iot-monitoring-node-exporter` | Memória, processador e disco da máquina |
| `iot-monitoring-loki` | Guarda os logs (volume `loki_data`) |
| `iot-monitoring-alloy` | Lê a saída dos containers da plataforma, e só deles |
| `iot-monitoring-docker-proxy` | Única peça com acesso ao Docker, numa rede sem internet. Responde só à lista, ao estado e aos logs dos containers, sem as senhas deles |
| `iot-monitoring-stack-watch` | Anota o estado de cada container uma vez por minuto |

As telas ficam em `grafana/dashboards/*.json`. Mudou o arquivo, o Grafana recarrega sozinho; pela tela não dá para salvar.
Container novo na plataforma: incluir o nome em `alloy/config.alloy` e em `stack-watch/stack-watch.sh`; se ele der números, também em `prometheus/prometheus.yml`.

Cada serviço Java publica os números numa porta própria (`/actuator/prometheus`, porta principal + 1100), só na rede do Docker. O monitoramento não recebe senha de Postgres nem de Redis.

## Segurança

Só o `stack-watch` e a configuração são nossos; o resto são programas prontos, sem modificação. Nenhum container roda com
privilégio, todos têm o disco só para leitura e só o Grafana abre porta, em `127.0.0.1`.

O acesso ao Docker é o ponto sensível: quem fala com ele lê qualquer arquivo e senha dos containers. Por isso passa pelo
`docker-proxy` (`docker-proxy/nginx.conf` e `view.js`), que recusa todo o resto. Não troque por um proxy "só leitura"
comum: os que liberam a rota `/containers` entregam também os arquivos.

As imagens passam pelo Trivy a cada push (`security.yml`): falha crítica com correção reprova.

Os alertas ficam em `grafana/provisioning/alerting`. Teste de tudo: `python3 tests/monitoring/check.py`.
