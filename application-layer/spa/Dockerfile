FROM node:22-alpine AS build
WORKDIR /app

ARG PROXY_URL=
ARG NPM_NO_PROXY=localhost,127.0.0.1

COPY package*.json ./
# proxy only for this step, so it is not stored in the image config
RUN HTTP_PROXY="$PROXY_URL" HTTPS_PROXY="$PROXY_URL" NO_PROXY="$NPM_NO_PROXY" npm ci --maxsockets 1

COPY . .

# Markers: spa-config.sh puts the values of each installation in their place when the container starts
RUN VITE_BASE_PATH=/__SPA_BASE_PATH__/ VITE_CARTO_API_KEY=__CARTO_API_KEY__ npm run build

FROM nginx:1.30-alpine
# The base image is rebuilt less often than its packages get security fixes
RUN apk upgrade --no-cache
COPY --from=build /app/dist /usr/share/spa
COPY nginx.conf /etc/nginx/conf.d/default.conf
COPY --chmod=755 spa-config.sh /docker-entrypoint.d/40-spa-config.sh
