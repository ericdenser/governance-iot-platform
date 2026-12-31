# Backup da stack

O container `iot-backup` guarda, cifrado com o [restic](https://restic.net):

| O quê | Quando |
|---|---|
| Bancos `cmdb_iot`, `keycloak` e `event_handler`, binários do MinIO, o `.env` e a pasta `secrets/` | De hora em hora |
| Telemetria (InfluxDB) | Uma vez por dia |
| Teste: restaura o último backup num Postgres temporário e compara a contagem de cada tabela | Uma vez por semana |

Ficam 24 backups de hora em hora, 7 diários, 4 semanais e 6 mensais, em `BACKUP_DIR` (padrão `~/governance-iot-backup`),
fora dos volumes do Docker.

## Cópia fora da máquina

Com `BACKUP_REMOTE_REPOSITORY` no `.env` e as duas chaves em `secrets/`, cada backup vai também para um S3, cifrado, numa
pasta por mês (`.../2026-12`). Cada pasta é um repositório completo. O `iot-backup` nunca apaga nem regrava nada lá, e o
teste semanal confere se a pasta do mês abre.

Isso permite travar o bucket, para que nem quem invadir a máquina consiga apagar as cópias. No provedor:

- chave limitada a esse bucket, que só lista, lê (inclusive a trava) e envia: sem apagar e sem mudar o bucket. As chaves
  "leitura e escrita" prontas de alguns provedores podem as duas coisas; confira as permissões;
- trava de retenção de 60 dias no bucket inteiro. Menos de 32 dias não serve: a pasta usa o mês todo o que subiu no dia 1º;
- regra de ciclo de vida que apaga os objetos com mais de 100 dias. Sem ela, o espaço só cresce.

Com `BACKUP_REMOTE_LOCK_DAYS=60` no `.env`, cada cópia confere se o arquivo recém-enviado saiu travado por esse prazo. Se não
saiu, o `iot-backup` fica `unhealthy` e o alerta **Backup** avisa. O mesmo vale se a trava não puder ser lida por mais de 4 h.

**Guarde a `BACKUP_PASSWORD` (`scripts/secrets.sh get BACKUP_PASSWORD`) também fora da máquina. Sem ela nenhum backup abre.**

## Comandos

```bash
make backup                       # agora; use antes de atualizar
make backup-list
make backup-test                  # não toca no banco real
make restore SNAPSHOT=latest      # ou o id da lista; INFLUX=1 inclui a telemetria
```

`make status` mostra o `iot-backup` como `unhealthy` se o último backup bom estiver atrasado, se o teste de restauração
falhar (o da cópia remota inclusive) ou se a cópia remota atrasar. O motivo: `docker exec iot-backup stack-backup health`. Ao ligar a cópia remota, a
primeira sai logo, sem esperar a próxima hora.

O `make restore` guarda o estado atual, para quem escreve nos bancos, restaura cada banco ao lado do atual e só troca
quando todos estiverem completos. O que mudou depois do backup se perde, e um device provisionado depois dele precisa ser
provisionado de novo.

## A máquina se perdeu

1. Clone o repositório e copie a pasta do backup para a máquina nova. Se só sobrou a cópia de fora, baixe a pasta do mês:

   ```bash
   mkdir -p ~/governance-iot-backup
   docker run --rm --user "$(id -u):$(id -g)" -v ~/governance-iot-backup:/repo -e RCLONE_CONFIG=/dev/null \
     -e RCLONE_CONFIG_OUT_TYPE=s3 -e RCLONE_CONFIG_OUT_PROVIDER=Other -e RCLONE_CONFIG_OUT_ENDPOINT=https://... \
     -e RCLONE_CONFIG_OUT_ACCESS_KEY_ID=... -e RCLONE_CONFIG_OUT_SECRET_ACCESS_KEY=... \
     rclone/rclone copy out:<bucket>/<pasta>/<ano-mês> /repo
   ```
2. Na raiz do repositório, recupere o `.env` e as senhas, com a `BACKUP_PASSWORD` que você guardou:

   ```bash
   from_backup() { docker run --rm -v ~/governance-iot-backup:/repo:ro -e RESTIC_PASSWORD=... \
     restic/restic -r /repo --no-lock dump --tag stack latest "$1"; }
   from_backup /work/current/env > .env
   from_backup /work/current/secrets | tar x --strip-components=2
   make init-secrets
   ```

   Num backup de antes de 2026-12-25 as senhas estão no `.env`, e a segunda linha não acha a pasta: o `make init-secrets`
   as leva para o lugar.

3. `./update-address` se o IP mudou, e `make up-build` (com `IMAGE_VERSION` no `.env`, ele baixa as imagens em vez de compilar).
4. `make restore SNAPSHOT=<id> INFLUX=1`. A stack nova já gravou um backup dela mesma, vazio: escolha em `make backup-list`
   o último de antes. Na primeira semana a máquina nova não limpa nada, para não apagar os backups da que se perdeu.

## Testes

`test/run.sh` cria uma stack pequena só dele, copia, destrói e restaura. Precisa apenas do Docker.
