# syntax=docker/dockerfile:1
# CodeSentinel AI web container (Phase N3): the built frontend served by nginx, which also proxies /api, /oauth2 and
# /login/oauth2 to the backend. Build from the REPO ROOT (it needs deploy/nginx):
#   docker build -f frontend/Dockerfile -t codesentinel-web .
# Ignore rules: frontend/Dockerfile.dockerignore.

# --- build: the Vite production bundle ------------------------------------------------------------------------------
FROM node:24-alpine AS build
WORKDIR /app

COPY frontend/package.json frontend/package-lock.json ./
RUN --mount=type=cache,target=/root/.npm npm ci --no-audit --no-fund

COPY frontend/ ./
RUN npm run build

# --- serve: nginx with the same routing as production (deploy/nginx/docker/codesentinel.conf) ----------------------
FROM nginx:1.30-alpine

RUN rm -f /etc/nginx/conf.d/default.conf
COPY deploy/nginx/snippets/ /etc/nginx/snippets/
COPY deploy/nginx/docker/codesentinel.conf /etc/nginx/conf.d/codesentinel.conf
COPY --from=build /app/dist/ /usr/share/nginx/codesentinel/

EXPOSE 80

HEALTHCHECK --interval=15s --timeout=5s --start-period=10s --retries=3 \
    CMD wget -q -O /dev/null http://127.0.0.1/index.html || exit 1
