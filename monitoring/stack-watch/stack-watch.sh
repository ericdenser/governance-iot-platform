#!/bin/sh
# One line per container and minute. up: 2 working, 1 starting or unhealthy, 0 stopped or missing
services="spa bff govapi agent-mqtt mqtt-auth event-handler datalogger data-access broker keycloak postgres redis redis-streams minio influxdb backup"

# The name comes with or without the iot- prefix (CONTAINER_NAME variables in .env)
state_of() {
  wget -q -T 5 -O - "$DOCKER_API/containers/json?all=1&filters=%7B%22name%22%3A%5B%22%5E%2F%28iot-%29%3F$1%24%22%5D%7D"
}

while :; do
  for s in $services; do
    if ! json=$(state_of "$s"); then
      echo "level=ERROR msg=\"Docker não respondeu\""
      break
    fi
    state=$(echo "$json" | grep -o '"State":"[a-z]*"' | head -1 | cut -d'"' -f4)
    status=$(echo "$json" | grep -o '"Status":"[^"]*"' | head -1 | cut -d'"' -f4)
    level=INFO
    case "$state/$status" in
      running/*unhealthy*) up=1 level=WARN ;;
      running/*"health: starting"*) up=1 ;;
      running/*) up=2 ;;
      *) up=0 level=ERROR ;;
    esac
    echo "level=$level container=$s up=$up state=${state:-missing} status=\"${status:-não existe}\""
  done
  sleep 60
done
