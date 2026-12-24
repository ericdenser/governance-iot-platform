# Core portátil

O core do firmware, sem nenhuma dependência de hardware: o hardware entra pela porta (`gov_port.h`).
É o core do firmware operacional e dos firmwares de produto (ex.: estação). O core antigo
(`../governance_core`, só ESP-IDF) foi removido desta branch; a `main` (mTLS) ainda usa a cópia dela.
O firmware de provisionamento ESP32 não usa core nenhum (código próprio em `main/src`).

| Pasta | O que é |
|---|---|
| `governance_core/` | O core. Só usa C/C++ padrão, cJSON, nanopb e `gov_port.h`. |
| `gov_port_esp32/` | A porta para ESP-IDF (WiFi, NVS, esp-mqtt, OTA, deep sleep...). |
| `gov_port_linux/` | A porta para Linux (Raspberry Pi e similares) e o firmware `gov-linux`. |
| `gov_port_posix/` | A porta para PC, com rede, broker e OTA simulados. Usada nos testes. |
| `test/` | Cenários que rodam o core no PC. |

## Como funciona

O core nunca chama a API de um fabricante. Tudo que ele precisa do hardware está na
tabela `gov_port_t` (`governance_core/include/gov_port.h`). Um hardware novo é
suportado preenchendo essa tabela e chamando:

```c
governance_core_run(&minha_porta, &config, &hooks);
```

As entradas se dividem em:

- **Obrigatórias:** log, relógio monotônico, sleep, restart, threads, mutex e
  semáforo, armazenamento chave/valor, rede e cliente MQTT. Sem alguma delas,
  `governance_core_run` devolve `GOV_ERR_INVALID_ARG`.
- **Opcionais:** HTTP, OTA, motivo do reset, deep sleep, watchdog, ajuste de
  relógio, NTP, RAM externa, RAM retida, temperatura do chip. Deixe `NULL` o que o
  hardware não tem.

O que acontece quando falta uma opcional:

| Falta | Comportamento do core |
|---|---|
| `ota` | Comandos `UPDATE` e `FIRMWARE_ROLLBACK` são recusados e reportados como erro. Sem validação de imagem nem rollback por crash. |
| `deep_sleep` | Comando `DEEP_SLEEP` recusado e reportado. Ciclo de deep sleep e hibernação por bateria são ignorados. |
| `http_request` | Não há como buscar o JWT: o device não conecta no broker (o log avisa no boot). |
| `reset_reason` | Sem contagem de crashes. |
| `wdt_*` | Sem watchdog. |
| `set_time` / `ntp_sync` | Relógio fica como o hardware entregar; timestamps podem sair errados. |
| `alloc_large` | Buffer de telemetria usa `malloc` e fica limitado a 30 leituras. |
| `retained_ram` | O JWT é buscado de novo a cada despertar do deep sleep. |
| `read_temp_c` | Sem `temp_c` nativo na telemetria (nem alerta de temperatura alta, a não ser que um plugin ou a aplicação envie). |

Métricas de plataforma: o core acrescenta `rssi` (de `net_info`, quando diferente de 0)
e `temp_c` (de `read_temp_c`) em toda telemetria, mesmo sem plugins. Se um plugin ou a
aplicação já mandou a mesma chave, vale o valor dele.

As configurações (broker, intervalos, etc.) vão em `gov_config_t`, em vez de
`CONFIG_*` do menuconfig. No ESP32, `gov_config_from_kconfig()` preenche a partir
do menuconfig, com os mesmos nomes de opção de antes.

## Compilar o firmware ESP32 com este core

Os firmwares e os plugins de sensor usam `governance_core_init(&hooks)` e `gov_sensor.h`.
O `CMakeLists.txt` do firmware operacional inclui `governance_core/`, `gov_port_esp32/` e `../gov_plugins`:

```bash
cd FIRM_OPERATIONAL_MQTT_PROTOBUFF
idf.py build
```

## Testar no PC

```bash
IDF_PATH=~/.espressif/v5.5.4/esp-idf sh test/run.sh
```

O `IDF_PATH` só é usado para achar o `cJSON.c`. Roda o `test_units` (kernel de sensores e buffer na RAM, sem o core
no ar) e o `test_core` (o core inteiro contra a placa simulada), um cenário por processo.

## Firmware Linux (Raspberry Pi, PC e similares)

`gov_port_linux/` é o mesmo core rodando como um programa do Linux. Deep sleep,
watchdog e ajuste de relógio ficam `NULL`, porque o sistema cuida disso.

```bash
cd gov_port_linux
sh build-arm64.sh                  # gera build_arm64/gov-linux para ARM64 (só precisa de Docker)

# ou, na própria máquina (gera para a arquitetura dela, ex.: x86_64):
sudo apt install g++ make libmosquitto-dev libcurl4-openssl-dev libcjson-dev
make                               # gera build/gov-linux
```

O `gov-linux` é o firmware de provisioning de um **perfil de hardware Linux**
(`LINUX_ARM64` já existe; outros, como x86_64, são cadastrados na tela Hardware com
a arquitetura certa). Cadastre o binário na tela de Firmware, no perfil dele,
marcando "provisioning": a plataforma recusa um executável de outra arquitetura.
O servidor precisa das
variáveis `DEVICE_MQTT_URI`, `DEVICE_KEYCLOAK_URL`, `DEVICE_KEYCLOAK_REALM` e
`DEVICE_API_URL` (endereços que o dispositivo usa para chegar na plataforma).

Tudo fica numa pasta de estado (`$GOV_HOME`, padrão `/var/lib/governance`):

```
config                      broker, Keycloak, intervalos, comando do script
kv/<namespace>/<chave>      valores persistentes (um arquivo por chave)
versions/<slot>/app         uma versão da aplicação por pasta
current  -> versions/...    versão em uso
previous -> versions/...    versão para rollback
```

`config`:

```
mqtt_broker_uri = mqtt://<HOST_IP>:1883
keycloak_url = http://<HOST_IP>:8080
keycloak_realm = IOT-REALM
api_url = http://<HOST_IP>:5173
telemetry_interval_ms = 5000
app_cmd = python3 -u {app}
```

### Provisionamento

Na tela de Provisionamento, escolha o perfil Linux da máquina e gere o pacote. No
dispositivo (Raspberry Pi OS / Debian, com internet e um usuário com sudo):

```bash
unzip flash_package_<nome>.zip -d governance && cd governance && sh install.sh
```

O instalador pede a senha do sudo, confere se o `gov-linux` é da arquitetura da
máquina, cria o usuário `governance`, instala o serviço, grava o `device_id` e o
token e espera o registro na plataforma, dizendo se deu certo. Para remover:
`sudo governance-uninstall` (o device continua cadastrado na plataforma). Na primeira subida o `gov-linux` troca o token
pelas credenciais (`/provisioning/activate`), informa o modelo da placa e o
dispositivo fica ativo, ainda sem aplicação. A aplicação chega pelo primeiro
`UPDATE`.

### Teste passo a passo

1. No `.env` da plataforma, defina `DEVICE_MQTT_URI`, `DEVICE_KEYCLOAK_URL`,
   `DEVICE_KEYCLOAK_REALM` e `DEVICE_API_URL` (modelo no `.env.example`).
2. `make rebuild SVC="govapi bff spa"`.
3. `sh gov_port_linux/build-arm64.sh` (ou `make` na arquitetura da máquina).
4. Firmware → perfil Linux → Novo firmware: envie o `gov-linux` marcando
   "provisioning".
5. Provisionamento → perfil Linux → Gerar pacote. Copie o zip para o dispositivo e
   rode o comando da seção anterior.
6. Aguarde o dispositivo ficar **Ativo** (a tela acompanha). Logs no dispositivo:
   `journalctl -u governance -f`.
7. Firmware → perfil Linux → Novo firmware: envie a aplicação (ver "Sensor por
   script") e faça o deploy para o dispositivo.
8. Confira no detalhe do dispositivo a versão, o sensor ativo e a telemetria.
9. Opcional: suba uma segunda versão, faça o deploy e envie `FIRMWARE_ROLLBACK`.

Para reinstalar no mesmo hardware, exclua antes o dispositivo antigo na
plataforma: o MAC fica preso a ele mesmo depois de revogado.

### Sensor por script

O firmware inicia `app_cmd` como processo filho e lê o que ele imprime: um objeto
JSON por linha, só com números.

```python
print(json.dumps({"t_air": 21.5, "humidity": 60}), flush=True)
```

`temp_c` e `rssi` já saem do próprio `gov-linux` (temperatura da CPU e sinal do
Wi-Fi); use outros nomes para os dados da aplicação.

A aplicação é um arquivo só: script começando com `#!`, zipapp Python (`.pyz`) ou
executável da arquitetura do perfil. Para um executável, use `app_cmd = {app}` no `config`.

Para a plataforma saber qual sensor é, declare-o numa linha perto do início do
arquivo (num script, como comentário):

```python
# GOVSENSOR:{"code":"dht22","pins":{"DATA":4},"metrics":["t_air","humidity"]}
```

Sem essa linha o sensor aparece como `script`. Só a primeira declaração é usada.
Se o processo morrer, o sensor fica inativo e o firmware tenta iniciá-lo de novo.
Até 16 valores por linha; nomes com até 15 caracteres.

### Atualização (OTA)

O que a plataforma envia no `UPDATE` é a aplicação, não o `gov-linux`.

| Passo | O que acontece |
|---|---|
| `UPDATE` | Baixa o arquivo para `versions/<novo>/app`, aponta `current` para ele, guarda o anterior em `previous` e reinicia o processo. |
| Validação | Ao conectar no broker, a versão é confirmada e o device reporta `OTA_SUCCESSFUL`. |
| Não validou | Depois de 3 inícios sem confirmar, `current` volta para `previous` sozinho. A versão fica banida e o device reporta `FIRMWARE_ROLLBACK`. |
| `FIRMWARE_ROLLBACK` | `current` e `previous` trocam de lugar e o processo reinicia. |

O firmware em si (`gov-linux`) não é atualizado por OTA: se ele fosse trocado por
um binário que não sobe, ninguém desfaria.

## Portar para outro hardware

1. Copie `gov_port_posix/gov_port_posix.cpp` como ponto de partida.
2. Implemente as entradas obrigatórias com a API do seu hardware.
3. Implemente as opcionais que ele tiver; deixe as outras em `NULL`.
4. Chame `governance_core_run` com a tabela.

O armazenamento chave/valor precisa conter o que o provisionamento grava hoje:
`crypto_store/{device_id, wifi_ssid, wifi_pass, client_id, client_secret}` e
`main_store/{fw_version, fw_sha}`. A rede reserva (`wifi2_ssid`, `wifi2_pass`) é opcional.

## Wi-Fi reserva e troca de rede

- **Duas redes:** `crypto_store/wifi_ssid`/`wifi_pass` (principal) e `wifi2_ssid`/`wifi2_pass` (reserva, opcional,
  gravada pelo pacote de instalação ou pelo comando `WIFI_SET`).
- **Conexão:** o core tenta a principal (`max_net_retries`). Se falhar e houver reserva, conecta nela e abre o erro
  `WIFI_ON_BACKUP` (detalhes `primary_ssid`, `reason`). A cada boot começa pela principal; conectou nela, o erro é
  resolvido. O core não volta sozinho para a principal enquanto está conectado na reserva.
- **Queda em funcionamento:** quando o rádio esgota as tentativas na rede em uso (`net_gave_up` da porta), o core vai
  direto para a outra: da principal para a reserva, ou da reserva para a principal. As duas fora: tenta de novo a cada
  ~10 s. Na reserva, só volta à principal num reinício ou se a reserva cair. Sem reserva gravada nada muda.
- **Deep sleep:** cada despertar tenta a principal (todas as tentativas) e só depois a reserva.
- **`WIFI_SET`** `{"ssid","password"}`: SSID de 1 a 32 bytes, senha vazia (rede aberta) ou de 8 a 63 caracteres.
  Grava a reserva sem trocar a conexão e publica `COMMAND_COMPLETE` na hora. O comando nunca vai para o log.
- **`WIFI_SWITCH`** `{}`: exige reserva gravada. Grava `crypto_store/wifi_switch = 1` e reinicia em 5 s. No boot tenta
  a reserva; só quando o MQTT conecta nela as redes trocam de lugar e sai o `COMMAND_COMPLETE`. Senão volta para a
  rede anterior e abre `WIFI_SWITCH_FAILED` com `reason`:
  - `wifi`: não conectou na rede nova;
  - `broker`: conectou, mas o MQTT não subiu em `wifi_switch_broker_timeout_s` (60 s): reinicia e volta;
  - `reboot`: o device reiniciou no meio da tentativa.
- `wifi_switch`: 1 pedido, 2 tentando, 3 sem broker, 4 trocando as redes. A troca guarda a principal antiga em
  `wifi_old_ssid`/`wifi_old_pass` antes de gravar; um boot com 4 termina a troca.
- No ESP32 o port aplica as credenciais a cada `net_connect`. Linux não usa (o Wi-Fi é do sistema).

## Troca de plataforma e cópia da identidade

- **Endereço da plataforma:** `crypto_store/plat_mqtt`, `plat_kc` e `plat_realm`, gravados pelo pacote de instalação ou
  por `PLATFORM_SET`. Sem eles vale o `menuconfig`. OTA não mexe neles.
- **`PLATFORM_SET`** `{"mqtt","keycloak","realm"}`: guarda o endereço novo como candidato e reinicia. No boot o device
  tenta o candidato; só passa a valer quando o token **e** o MQTT funcionam nele. Senão volta ao endereço anterior e abre
  `PLATFORM_SET_FAILED`. O limite é `platform_switch_timeout_s` (120 s), que pode passar em até ~15 s.
- O `client_id` e o `client_secret` não mudam: o client do device precisa existir no Keycloak novo com o mesmo segredo.
- É recusado (`COMMAND_RESPONSE_INVALID`) com endereço inválido, OTA em andamento ou não confirmada, ou outra troca de rede
  ou de plataforma pendente.
- **Cópia da identidade (`gov_id`):** segunda partição NVS com client, segredo, redes, endereço da plataforma e versão do
  firmware, com CRC. Se a NVS principal não abre, o core só a apaga quando há cópia válida: restaura, reinicia o uso e abre
  `IDENTITY_RESTORED`. Sem cópia não apaga nada, espera 30 s e reinicia.
- Sem a partição `gov_id` na tabela o device funciona igual, só que sem a cópia. Linux não usa nenhum dos dois.

## Sem Wi-Fi ou com a plataforma fora do ar

- **Token:** é reaproveitado enquanto faltar mais que a margem de renovação para expirar: o menor entre
  `token_margin_s` e 1/5 da validade, no mínimo 30 s (60 s com o token de 300 s). A mesma margem agenda o refresh
  preventivo. Pedido falhou (Keycloak fora, 503), o próximo só sai depois de `jwt_retry_s` (60 s). Um token que ainda
  não expirou, mesmo dentro da margem de renovação, continua sendo usado para conectar. O refresh preventivo só
  derruba a conexão depois de ter o token novo e reconecta na hora (sem a espera de 5–10 s das quedas do broker,
  que servem para espalhar a frota); se o Keycloak não responde, a conexão fica como está. Com o token de 300 s o
  refresh acontece a cada 240 s, e a reconexão é necessária: o `mqtt-auth` confere a validade do token na ACL.
- **Sem deep sleep:** sem Wi-Fi, sem token ou sem broker no boot, o device descobre os sensores e segue lendo (com
  `telemetry_buffer`, as leituras ficam guardadas). O Wi-Fi é tentado de novo a cada ~10 s e o token a cada
  `jwt_retry_s`; quando conecta, roda o `BOOT_AUDIT` (validação do OTA, comandos, troca de Wi-Fi) e envia o que foi
  guardado.
- **Deep sleep:** uma tentativa de conexão por despertar. Falhou: faz a leitura do ciclo, guarda no buffer na flash
  (se houver) e dorme até o próximo ciclo (`DEEP_SLEEP`). Sem buffer na flash a leitura se perde.
- **Boot timeout:** cancelado quando as tasks de operação sobem, também no ciclo de deep sleep, exceto numa imagem de
  OTA ainda não confirmada no broker: essa reinicia no timeout para o bootloader voltar à imagem anterior.

## Comando UPDATE

- `version`, `url` e `versionSHA` obrigatórios e não vazios; faltou algum, o comando é recusado com erro
  `COMMAND_RESPONSE_INVALID` e o device segue operando (antes, versão ou SHA vazio deixava o device parado em
  `OTA_FOUND`, sem status nem telemetria, até reiniciar).
- Um download por vez: a trava é uma flag do `CommandProcessor`, ligada ao criar a task de OTA e desligada quando
  ela falha (no sucesso o device reinicia). Não depende do estado do device, que muda com qualquer erro ou
  reconexão no meio do download; um `UPDATE` repetido durante o download é ignorado.

## Buffer de telemetria

- Ligado por `telemetry_buffer`. Fica na flash quando a porta entrega `telemetry_store` (no ESP32, a partição
  `gov_tlm`, tipo 0x40, subtipo 0x01, com `GOV_TELEMETRY_BUFFER_FLASH`); senão na RAM (`telemetry_buffer_size`, PSRAM
  quando há, 30 leituras sem ela).
- **Flash (`FlashRing`):** slots de 512 B (mensagem até 484 B), 2 MB = 4096 leituras. Sobrevive a reinício, deep
  sleep e falta de energia. O `magic` do slot é gravado por último: uma queda no meio da gravação perde só aquela
  leitura. Cheio, apaga o setor mais antigo (8 leituras) e conta como descartadas. O PUBACK zera um byte do slot, sem
  apagar. Cada setor é apagado uma vez por volta do anel.
- **Hora:** leitura com relógio válido leva a própria hora. Sem relógio, a hora sai do uptime daquele boot; uma
  leitura sem hora válida de um boot anterior é descartada no envio (log `sem hora valida`), porque não há como saber
  quando foi feita.
- **Ciclo de deep sleep com buffer:** dorme quando a leitura do ciclo e tudo o que estava guardado foram confirmados
  pelo broker. Se nada for publicado nem confirmado por `deep_sleep_stall_s` (`GOV_DEEP_SLEEP_OPERATIONAL_TIMEOUT_S`,
  60 s), dorme mesmo assim (`TIMEOUT_SLEEP`); o que sobrou sai no próximo despertar.
