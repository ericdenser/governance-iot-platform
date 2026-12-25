SHELL := /bin/bash

# Diretorio deste Makefile (funciona chamando de qualquer subdir).
REPO_ROOT := $(shell dirname $(realpath $(firstword $(MAKEFILE_LIST))))
ENV_FILE  := $(REPO_ROOT)/.env

# Docker network shared by the composes: same value they read from .env (default app-net)
DOCKER_NETWORK := $(or $(shell grep -E '^DOCKER_NETWORK=' $(ENV_FILE) 2>/dev/null | tail -1 | cut -d= -f2- | tr -d '\r'),app-net)
# Internal network where consumer projects (station BFF, alerts) reach only the data-access service
DATA_ACCESS_NETWORK := $(or $(shell grep -E '^DATA_ACCESS_NETWORK=' $(ENV_FILE) 2>/dev/null | tail -1 | cut -d= -f2- | tr -d '\r'),data-access-net)

# Espera maxima (s) no up. Depois de um clean o Keycloak importa o realm e cria
# o schema do zero. Sobrescreva na chamada: make up KEYCLOAK_WAIT_S=600
KEYCLOAK_WAIT_S ?= 300
SERVICE_WAIT_S  ?= 180

# Set by make version: the images come ready from the registry instead of being built here
IMAGE_VERSION := $(shell grep -E '^IMAGE_VERSION=' $(ENV_FILE) 2>/dev/null | tail -1 | cut -d= -f2- | tr -d '\r')

# Backups go to a folder of whoever runs make; the container writes with the same uid (Postgres refuses root)
BACKUP_DIR := $(or $(shell grep -E '^BACKUP_DIR=' $(ENV_FILE) 2>/dev/null | tail -1 | cut -d= -f2- | tr -d '\r'),$(HOME)/governance-iot-backup)
export BACKUP_UID := $(shell u=$$(id -u); [ $$u -eq 0 ] && echo 1000 || echo $$u)

# Composes de infra e serviços.
INFRA_COMPOSE := $(REPO_ROOT)/docker-compose.yml
# down/restart/clean never create containers, so the required admin passwords are not used there:
# placeholders keep the compose interpolation from blocking them (up still requires the real ones)
NO_CREATE_ENV := KEYCLOAK_ADMIN_PASSWORD=$${KEYCLOAK_ADMIN_PASSWORD:-unused} IOT_ADMIN_PASSWORD=$${IOT_ADMIN_PASSWORD:-unused} BACKUP_PASSWORD=$${BACKUP_PASSWORD:-unused}
SERVICE_COMPOSES := \
	$(REPO_ROOT)/service-layer/mqtt-auth/docker-compose.yml \
	$(REPO_ROOT)/service-layer/governanceApi/governanceApi/docker-compose.yml \
	$(REPO_ROOT)/service-layer/agents/agent-mqtt/docker-compose.yml \
	$(REPO_ROOT)/service-layer/event-handler/docker-compose.yml \
	$(REPO_ROOT)/service-layer/datalogger/datalogger/docker-compose.yml \
	$(REPO_ROOT)/service-layer/data-access/docker-compose.yml \
	$(REPO_ROOT)/application-layer/bff/docker-compose.yml \
	$(REPO_ROOT)/application-layer/spa/docker-compose.yml \
	$(REPO_ROOT)/service-layer/stack-backup/docker-compose.yml

# Tela de logs, separada: nenhum comando da plataforma mexe nela
MONITORING_COMPOSE := $(REPO_ROOT)/monitoring/docker-compose.yml

# Cores ANSI pra outputs.
CYAN   := \033[36m
GREEN  := \033[32m
YELLOW := \033[33m
RED    := \033[31m
RESET  := \033[0m

.DEFAULT_GOAL := help

.PHONY: help check-env init-secrets init-minio net build version up up-build down restart ps status logs clean setup keycloak-data-access keycloak-device-roles keycloak-hardening keycloak-admin-password influx-read-token backup backup-dir backup-list backup-test restore monitoring-up monitoring-down alerts-telegram

help:  ## Lista todos os comandos disponiveis
	@printf "$(CYAN)Governance IoT — comandos disponiveis:$(RESET)\n\n"
	@awk 'BEGIN {FS = ":.*?## "} \
		/^[a-zA-Z_-]+:.*?## / { printf "  $(GREEN)%-14s$(RESET) %s\n", $$1, $$2 }' \
		$(MAKEFILE_LIST)
	@printf "\n$(YELLOW)Uso:$(RESET) make <comando>\n"

check-env:  ## Valida que .env existe e tem os campos obrigatorios
	@if [ ! -f "$(ENV_FILE)" ]; then \
		printf "$(RED)ERRO:$(RESET) .env nao encontrado.\n"; \
		printf "Rode: $(CYAN)cp .env.example .env$(RESET) e edite antes de continuar.\n"; \
		exit 1; \
	fi
	@if ! grep -qE "^HOST_IP=..+$$" "$(ENV_FILE)"; then \
		printf "$(RED)ERRO:$(RESET) HOST_IP nao setado em .env.\n"; \
		printf "Edite o arquivo e coloque o IP/hostname da maquina host.\n"; \
		exit 1; \
	fi
	@# The realm password policy asks for 10+ characters; a shorter admin password makes the realm import fail
	@for var in KEYCLOAK_ADMIN_PASSWORD IOT_ADMIN_PASSWORD; do \
		val=$$(grep -E "^$$var=" "$(ENV_FILE)" | tail -1 | cut -d= -f2-); \
		if [ $${#val} -lt 10 ]; then \
			printf "$(RED)ERRO:$(RESET) $$var precisa de 10+ caracteres (politica de senha do realm).\n"; \
			printf "Gere uma: $(CYAN)python3 -c 'import secrets; print(secrets.token_urlsafe(18))'$(RESET)\n"; \
			exit 1; \
		fi; \
	done
	@if ! grep -qE "^BACKUP_PASSWORD=..+$$" "$(ENV_FILE)"; then \
		printf "$(RED)ERRO:$(RESET) BACKUP_PASSWORD nao setada em .env. Rode $(CYAN)make init-secrets$(RESET) (so preenche o que falta).\n"; \
		exit 1; \
	fi
	@printf "$(GREEN)OK$(RESET) .env valido\n"

init-secrets:  ## Gera todos os secrets vazios ou "changeme" no .env (idempotente)
	@if [ ! -f "$(ENV_FILE)" ]; then \
		printf "$(RED)ERRO:$(RESET) .env nao encontrado. Rode $(CYAN)cp .env.example .env$(RESET) antes.\n"; \
		exit 1; \
	fi
	@# Hex only: the Keycloak realm is rendered with sed, so |, & or quotes would break it.
	@# MinIO limits: access key 3-20 chars, secret key 8-40 chars.
	@for var in GOVAPI_CLIENT_SECRET BFF_CLIENT_SECRET AGENT_MQTT_CLIENT_SECRET \
	            POSTGRES_PASSWORD INFLUX_PASSWORD INFLUX_TOKEN \
            REDIS_SESSION_PASSWORD REDIS_STREAMS_PASSWORD \
	            MINIO_ROOT_PASSWORD MINIO_ACCESS_KEY MINIO_SECRET_KEY BACKUP_PASSWORD GRAFANA_ADMIN_PASSWORD; do \
		current=$$(grep -E "^$$var=" "$(ENV_FILE)" | cut -d= -f2-); \
		if [ -z "$$current" ] || [ "$$current" = "changeme" ] || [ "$$current" = "changeme-influx-token" ]; then \
			case $$var in \
				MINIO_ACCESS_KEY) new="gov$$(openssl rand -hex 8)" ;; \
				MINIO_*)          new=$$(openssl rand -hex 16) ;; \
				*)                new=$$(openssl rand -hex 24) ;; \
			esac; \
			if grep -qE "^$$var=" "$(ENV_FILE)"; then \
				sed -i "s|^$$var=.*|$$var=$$new|" "$(ENV_FILE)"; \
			else \
				echo "$$var=$$new" >> "$(ENV_FILE)"; \
			fi; \
			printf "$(GREEN)OK$(RESET) $$var gerado\n"; \
			[ $$var != BACKUP_PASSWORD ] || printf "$(YELLOW)IMPORTANTE:$(RESET) guarde a BACKUP_PASSWORD tambem fora desta maquina; sem ela o backup nao abre.\n"; \
		else \
			printf "$(YELLOW)SKIP$(RESET) $$var ja setado (nao sobrescreve)\n"; \
		fi; \
	done
	@# Admin passwords are typed by people, so they are not generated here
	@# make setup fills them right after, so it skips this warning
	@[ -n "$$SETUP_FILLS_ADMIN" ] || for var in KEYCLOAK_ADMIN_PASSWORD IOT_ADMIN_PASSWORD; do \
		current=$$(grep -E "^$$var=" "$(ENV_FILE)" | cut -d= -f2-); \
		if [ $${#current} -lt 10 ]; then \
			printf "$(RED)ATENCAO:$(RESET) $$var com menos de 10 caracteres. Defina uma senha no .env antes do primeiro make up.\n"; \
		fi; \
	done
	@printf "$(CYAN)Secrets prontos.$(RESET) Rode $(CYAN)make up$(RESET) pra subir.\n"

init-minio:  ## Cria bucket + access key no MinIO (idempotente, usa scripts/init_minio.sh)
	@bash $(REPO_ROOT)/scripts/init_minio.sh

net:  ## Cria as redes docker (compartilhada e data-access-net; idempotente)
	@if ! docker network inspect $(DOCKER_NETWORK) >/dev/null 2>&1; then \
		printf "$(CYAN)Criando rede docker '$(DOCKER_NETWORK)'...$(RESET)\n"; \
		docker network create $(DOCKER_NETWORK); \
	else \
		printf "$(GREEN)OK$(RESET) rede '$(DOCKER_NETWORK)' ja existe\n"; \
	fi
	@if ! docker network inspect $(DATA_ACCESS_NETWORK) >/dev/null 2>&1; then \
		printf "$(CYAN)Criando rede interna '$(DATA_ACCESS_NETWORK)' (so o data-access e os projetos consumidores)...$(RESET)\n"; \
		docker network create --internal $(DATA_ACCESS_NETWORK); \
	else \
		printf "$(GREEN)OK$(RESET) rede '$(DATA_ACCESS_NETWORK)' ja existe\n"; \
	fi

keycloak-data-access:  ## Prepara um realm existente para clientes de dados (role e permissoes do gov-api; idempotente)
	@bash scripts/keycloak-data-access.sh

keycloak-admin-password:  ## Troca as senhas dos dois admins (master e admin da plataforma) por aleatorias e grava no .env
	@bash scripts/keycloak-admin-password.sh

keycloak-hardening:  ## Endurece os realms existentes (forca bruta, politica de senha, eventos, admin-cli sem senha; idempotente)
	@bash scripts/keycloak-hardening.sh

keycloak-device-roles:  ## Tira a role padrao do realm (ROLE_USER) dos clients de device ja existentes (idempotente)
	@bash scripts/keycloak-device-roles.sh

influx-read-token:  ## Cria o token so de leitura do InfluxDB do data-access, grava no .env e recria o data-access se mudou
	@rc=0; ENV_FILE=$(ENV_FILE) bash scripts/influx-read-token.sh || rc=$$?; \
	if [ $$rc -eq 3 ]; then \
		if docker ps -a --format '{{.Names}}' | grep -qx iot-data-access; then \
			printf "$(CYAN)Recriando o data-access com o token novo...$(RESET)\n"; \
			docker compose --env-file $(ENV_FILE) -f $(REPO_ROOT)/service-layer/data-access/docker-compose.yml up -d --force-recreate --wait --wait-timeout $(SERVICE_WAIT_S); \
		fi; \
	elif [ $$rc -ne 0 ]; then exit $$rc; fi

build: check-env  ## Compila as imagens dos servicos; com make version, baixa as publicadas
	@if [ -n "$(IMAGE_VERSION)" ]; then \
		printf "$(CYAN)=== imagens publicadas, versao $(IMAGE_VERSION) ===$(RESET)\n"; \
		$(NO_CREATE_ENV) docker compose --env-file $(ENV_FILE) -f $(INFRA_COMPOSE) pull -q mosquitto || exit 1; \
		for f in $(SERVICE_COMPOSES); do docker compose --env-file $(ENV_FILE) -f $$f pull -q || exit 1; done; \
	else for f in $(SERVICE_COMPOSES); do \
		printf "$(CYAN)=== build: $$f ===$(RESET)\n"; \
		docker compose --env-file $(ENV_FILE) -f $$f build || exit 1; \
	done; fi

version: check-env  ## Usa as imagens prontas do GitHub. Uso: make version (a mais nova), VERSION=abc1234, ou VERSION=local para voltar a compilar
	@bash $(REPO_ROOT)/scripts/version.sh "$(VERSION)"
	@$(MAKE) --no-print-directory up-build

up: check-env net backup-dir  ## Sobe infra + servicos SEM rebuild (usa imagens existentes)
	@printf "$(CYAN)=== infra ===$(RESET)\n"
	@docker compose --env-file $(ENV_FILE) -f $(INFRA_COMPOSE) up -d
	@printf "$(CYAN)Aguardando postgres healthy...$(RESET)\n"
	@for i in $$(seq 1 30); do \
		if docker inspect --format '{{.State.Health.Status}}' iot-postgres 2>/dev/null | grep -q healthy; then \
			printf "$(GREEN)OK$(RESET) postgres healthy\n"; break; \
		fi; sleep 2; \
	done
	@printf "$(CYAN)Aguardando minio healthy...$(RESET)\n"
	@for i in $$(seq 1 30); do \
		if docker inspect --format '{{.State.Health.Status}}' iot-minio 2>/dev/null | grep -q healthy; then \
			printf "$(GREEN)OK$(RESET) minio healthy\n"; break; \
		fi; sleep 2; \
	done
	@printf "$(CYAN)Bootstrap MinIO (bucket + access key)...$(RESET)\n"
	@$(MAKE) --no-print-directory init-minio
	@printf "$(CYAN)Aguardando keycloak healthy (ate $(KEYCLOAK_WAIT_S)s; primeiro boot apos clean e o mais lento)...$(RESET)\n"
	@for i in $$(seq 1 $$(( $(KEYCLOAK_WAIT_S) / 2 ))); do \
		if docker inspect --format '{{.State.Health.Status}}' iot-keycloak 2>/dev/null | grep -q healthy; then \
			printf "$(GREEN)OK$(RESET) keycloak healthy em ~$$(( i * 2 ))s\n"; break; \
		fi; \
		if [ $$i -eq $$(( $(KEYCLOAK_WAIT_S) / 2 )) ]; then \
			printf "$(RED)ERRO:$(RESET) keycloak nao ficou healthy em $(KEYCLOAK_WAIT_S)s. Rode $(CYAN)docker logs iot-keycloak$(RESET) pra investigar.\n"; \
			exit 1; \
		fi; \
		sleep 2; \
	done
	@# Sobe apps sequencialmente com --wait: cada um bloqueia ate healthy antes
	@# do proximo subir. Se um falhar (crash/unhealthy), aborta com erro claro
	@# e nao continua puxando CPU pros seguintes.
	@for f in $(SERVICE_COMPOSES); do \
		printf "$(CYAN)=== up: $$f (aguardando healthy)$(RESET)\n"; \
		if ! docker compose --env-file $(ENV_FILE) -f $$f up -d --wait --wait-timeout $(SERVICE_WAIT_S); then \
			printf "$(RED)FALHOU:$(RESET) $$f nao ficou healthy em $(SERVICE_WAIT_S)s.\n"; \
			printf "Debug: $(CYAN)docker logs \$$(docker compose -f $$f ps -q | head -1)$(RESET)\n"; \
			exit 1; \
		fi; \
	done
	@$(MAKE) --no-print-directory status

up-build: build up  ## Build + up (usar primeira vez ou apos mudar codigo)

down:  ## Para todos os containers (mantem volumes); a tela de logs para com monitoring-down
	@for f in $(SERVICE_COMPOSES) $(INFRA_COMPOSE); do \
		printf "$(YELLOW)=== down: $$f ===$(RESET)\n"; \
		$(NO_CREATE_ENV) docker compose --env-file $(ENV_FILE) -f $$f down; \
	done
	@if [ -n "$$(docker ps -q --filter name=iot-monitoring-)" ]; then \
		printf "A tela de logs continua no ar. Para parar: $(CYAN)make monitoring-down$(RESET)\n"; \
	fi

restart: check-env  ## Reinicia todos os containers sem rebuild
	@for f in $(INFRA_COMPOSE) $(SERVICE_COMPOSES); do \
		printf "$(CYAN)=== restart: $$f ===$(RESET)\n"; \
		$(NO_CREATE_ENV) docker compose --env-file $(ENV_FILE) -f $$f restart; \
	done
	@$(MAKE) --no-print-directory ps

ps:  ## Lista status dos containers do stack
	@printf "$(CYAN)Containers do stack:$(RESET)\n"
	@docker ps --filter "name=iot-" --filter "name=infra_executor" \
		--format 'table {{.Names}}\t{{.Status}}\t{{.Ports}}'

status:  ## Status detalhado (health + restarts) de todos containers do stack
	@printf "$(CYAN)Health + restart count por container:$(RESET)\n"
	@# Aceita tanto `govapi` quanto `iot-govapi` (varia por CONTAINER_NAME no .env).
	@for base in postgres keycloak redis redis-streams broker minio influxdb govapi agent-mqtt event-handler datalogger data-access mqtt-auth bff spa backup; do \
		c=$$(docker ps -a --format '{{.Names}}' | grep -x "iot-$$base" | head -1); \
		[ -z "$$c" ] && c=$$(docker ps -a --format '{{.Names}}' | grep -x "$$base" | head -1); \
		if [ -n "$$c" ]; then \
			state=$$(docker inspect --format '{{.State.Status}}' $$c); \
			health=$$(docker inspect --format '{{if .State.Health}}{{.State.Health.Status}}{{else}}n/a{{end}}' $$c); \
			restarts=$$(docker inspect --format '{{.RestartCount}}' $$c); \
			ccode=32; \
			[ "$$state" != "running" ] && ccode=31; \
			[ "$$health" = "unhealthy" ] && ccode=31; \
			[ "$$health" = "starting" ] && ccode=33; \
			printf "  \033[$${ccode}m%-20s\033[0m state=%-10s health=%-10s restarts=%s\n" "$$c" "$$state" "$$health" "$$restarts"; \
		else \
			printf "  \033[33m%-20s\033[0m (nao existe)\n" "$$base"; \
		fi; \
	done

rebuild: check-env net backup-dir  ## Rebuild + recria so os servicos citados. Uso: make rebuild SVC=spa (ou SVC="bff spa")
	@if [ -z "$(SVC)" ]; then \
		printf "$(RED)ERRO:$(RESET) especifique o servico. Ex: $(CYAN)make rebuild SVC=spa$(RESET) (mqtt-auth, govapi, agent-mqtt, event-handler, datalogger, data-access, bff, spa, backup)\n"; \
		exit 1; \
	fi
	@if [ -n "$(IMAGE_VERSION)" ]; then \
		printf "$(RED)ERRO:$(RESET) esta maquina usa as imagens publicadas ($(IMAGE_VERSION)). Para compilar aqui: $(CYAN)make version VERSION=local$(RESET)\n"; exit 1; \
	fi
	@for svc in $(SVC); do \
		found=; \
		for f in $(SERVICE_COMPOSES); do \
			if docker compose --env-file $(ENV_FILE) -f $$f config --services 2>/dev/null | grep -qx "$$svc"; then \
				found=$$f; break; \
			fi; \
		done; \
		if [ -z "$$found" ]; then \
			printf "$(RED)ERRO:$(RESET) servico '$$svc' nao existe em nenhum compose de app\n"; exit 1; \
		fi; \
		printf "$(CYAN)=== rebuild: $$svc ===$(RESET)\n"; \
		docker compose --env-file $(ENV_FILE) -f $$found build $$svc || exit 1; \
		if ! docker compose --env-file $(ENV_FILE) -f $$found up -d --wait --wait-timeout $(SERVICE_WAIT_S) $$svc; then \
			printf "$(RED)FALHOU:$(RESET) $$svc nao ficou healthy em $(SERVICE_WAIT_S)s\n"; exit 1; \
		fi; \
		printf "$(GREEN)OK$(RESET) $$svc no ar\n"; \
	done

backup-dir:
	@mkdir -p "$(BACKUP_DIR)" && chmod 700 "$(BACKUP_DIR)"
	@if [ "$$(id -u)" -eq 0 ]; then chown $(BACKUP_UID) "$(BACKUP_DIR)"; fi

backup:  ## Faz um backup agora (use antes de atualizar a stack)
	@docker exec iot-backup stack-backup run

backup-list:  ## Lista os backups guardados
	@docker exec iot-backup stack-backup list

backup-test:  ## Restaura o ultimo backup num banco temporario e compara (nao toca no banco real)
	@docker exec iot-backup stack-backup check

restore:  ## Volta a stack a um backup. Uso: make restore SNAPSHOT=latest (INFLUX=1 inclui a telemetria)
	@SNAPSHOT="$(SNAPSHOT)" INFLUX="$(INFLUX)" CONFIRM="$(CONFIRM)" SKIP_SAFETY="$(SKIP_SAFETY)" bash $(REPO_ROOT)/scripts/restore.sh

logs:  ## Logs em tempo real de UM container. Uso: make logs SVC=iot-govapi
	@if [ -z "$(SVC)" ]; then \
		printf "$(RED)ERRO:$(RESET) especifique o container. Ex: $(CYAN)make logs SVC=iot-govapi$(RESET)\n"; \
		exit 1; \
	fi
	@docker logs -f --tail 100 $(SVC)

monitoring-up: init-secrets net  ## Sobe as telas de logs e numeros e os alertas (Grafana). A plataforma funciona igual sem elas
	@docker compose --env-file $(ENV_FILE) -f $(MONITORING_COMPOSE) up -d --wait --wait-timeout 180
	@port=$$(grep -E '^GRAFANA_HOST_PORT=' $(ENV_FILE) | tail -1 | cut -d= -f2-); \
	printf "$(GREEN)OK$(RESET) http://localhost:$${port:-3300}  usuario $(CYAN)admin$(RESET), senha em GRAFANA_ADMIN_PASSWORD no .env\n"

alerts-telegram:  ## Liga os alertas a um bot do Telegram (pede o token, acha o chat, manda um teste)
	@$(REPO_ROOT)/scripts/alerts-telegram.sh $(ENV_FILE)
	@$(MAKE) --no-print-directory monitoring-up

monitoring-down:  ## Para as telas e os alertas (o que ja foi guardado fica)
	@GRAFANA_ADMIN_PASSWORD=unused docker compose --env-file $(ENV_FILE) -f $(MONITORING_COMPOSE) down

clean:  ## PARA tudo E REMOVE volumes (DESTRUTIVO — pede confirmacao)
	@printf "$(RED)ATENCAO:$(RESET) isso vai apagar TODOS os volumes (postgres, minio, influx, redis).\n"
	@printf "Os backups em $(BACKUP_DIR) ficam.\n"
	@printf "Voce vai perder devices, firmwares, telemetria, sessoes.\n"
	@read -p "Tem certeza? Digite 'sim' pra continuar: " confirm; \
	if [ "$$confirm" != "sim" ]; then printf "$(YELLOW)Cancelado.$(RESET)\n"; exit 1; fi
	@for f in $(SERVICE_COMPOSES) $(INFRA_COMPOSE); do \
		$(NO_CREATE_ENV) docker compose --env-file $(ENV_FILE) -f $$f down -v; \
	done
	@printf "$(GREEN)OK$(RESET) tudo limpo\n"

setup:  ## Primeira vez ou apos make clean: .env, secrets, senhas dos admins, build, sobe tudo, hardening, token do Influx
	@if [ ! -f "$(ENV_FILE)" ]; then \
		cp $(REPO_ROOT)/.env.example $(ENV_FILE); \
		printf "$(GREEN)OK$(RESET) .env criado a partir do .env.example\n"; \
	fi
	@# Default HOST_IP: first address of this machine; devices must reach it, so it is shown for review
	@if ! grep -qE '^HOST_IP=..+$$' $(ENV_FILE) || grep -q '^HOST_IP=COLOQUE' $(ENV_FILE); then \
		ip=$$(hostname -I | awk '{print $$1}'); \
		sed -i "s|^HOST_IP=.*|HOST_IP=$$ip|" $(ENV_FILE); \
		grep -q '^HOST_IP=' $(ENV_FILE) || echo "HOST_IP=$$ip" >> $(ENV_FILE); \
		printf "$(YELLOW)HOST_IP=$$ip$(RESET) (confira no .env se os devices alcancam esse endereco)\n"; \
	fi
	@SETUP_FILLS_ADMIN=1 $(MAKE) --no-print-directory init-secrets
	@# Short admin passwords: a fresh install gets random ones; an existing Keycloak has them rotated in place
	@short=0; for var in KEYCLOAK_ADMIN_PASSWORD IOT_ADMIN_PASSWORD; do \
		val=$$(grep -E "^$$var=" $(ENV_FILE) | tail -1 | cut -d= -f2-); [ $${#val} -lt 10 ] && short=1; \
	done; \
	if [ $$short -eq 1 ]; then \
		project=$$($(NO_CREATE_ENV) docker compose --env-file $(ENV_FILE) -f $(INFRA_COMPOSE) config --format json | python3 -I -c "import sys,json; print(json.load(sys.stdin)['name'])"); \
		if docker volume ls -q --filter label=com.docker.compose.project=$$project --filter label=com.docker.compose.volume=postgres_data | grep -q .; then \
			printf "$(CYAN)Keycloak ja existe com senha curta: trocando no proprio Keycloak...$(RESET)\n"; \
			docker compose --env-file $(ENV_FILE) -f $(INFRA_COMPOSE) up -d keycloak; \
			$(MAKE) --no-print-directory keycloak-admin-password || exit 1; \
		else \
			for var in KEYCLOAK_ADMIN_PASSWORD IOT_ADMIN_PASSWORD; do \
				val=$$(grep -E "^$$var=" $(ENV_FILE) | tail -1 | cut -d= -f2-); \
				if [ $${#val} -lt 10 ]; then \
					new=$$(python3 -c 'import secrets; print(secrets.token_urlsafe(18))'); \
					if grep -qE "^$$var=" $(ENV_FILE); then sed -i "s|^$$var=.*|$$var=$$new|" $(ENV_FILE); else echo "$$var=$$new" >> $(ENV_FILE); fi; \
					printf "$(GREEN)OK$(RESET) $$var gerada (veja no .env)\n"; \
				fi; \
			done; \
		fi; \
	fi
	@$(MAKE) --no-print-directory up-build
	@$(MAKE) --no-print-directory keycloak-hardening
	@$(MAKE) --no-print-directory influx-read-token
	@printf "\n$(GREEN)Setup concluido.$(RESET) Login na SPA: usuario $(CYAN)admin$(RESET), senha em IOT_ADMIN_PASSWORD no .env.\n"
	@printf "Para gerar pacote de ESP32-S3, envie os dois arquivos de $(CYAN)platform-bins/$(RESET) na tela Hardware.\n"
