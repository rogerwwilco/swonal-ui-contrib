# syntax=docker/dockerfile:1

FROM node:22-slim AS builder

RUN apt-get update \
  && apt-get install -y --no-install-recommends openssl ca-certificates \
  && rm -rf /var/lib/apt/lists/*

WORKDIR /app

COPY package.json package-lock.json ./
RUN npm ci

COPY prisma ./prisma
RUN npx prisma generate

COPY tsconfig.json tsconfig.server.json vite.config.ts tailwind.config.js postcss.config.js ./
COPY src ./src
# Built-in exercises (packages/catalog, shared with the Android kiosk). They come in as the named
# build context "catalog" and land at /catalog, where src/server/services/exerciseCatalog.ts imports
# them; the build inlines them into dist. docker compose passes the context (additional_contexts,
# Compose v2.17+); plain BuildKit from the repo root:
#   docker build --build-context catalog=packages/catalog packages/server-app
COPY --from=catalog . /catalog

RUN npm run build

# Prune devDependencies (vite, vitest, typescript, tsx, tailwindcss, esbuild, @types/*) while
# preserving the generated Prisma Client and the exact locked Prisma CLI + engines so container
# startup can run `prisma db push --skip-generate` completely offline.
RUN mkdir -p /tmp/prisma-keep \
  && cp -a node_modules/.prisma /tmp/prisma-keep/.prisma \
  && cp -a node_modules/prisma /tmp/prisma-keep/prisma \
  && cp -a node_modules/@prisma /tmp/prisma-keep/@prisma \
  && npm prune --omit=dev \
  && rm -rf node_modules/typescript node_modules/@types node_modules/.bin/tsc node_modules/.bin/tsserver \
  && rm -rf node_modules/.prisma node_modules/prisma node_modules/@prisma \
  && mv /tmp/prisma-keep/.prisma node_modules/.prisma \
  && mv /tmp/prisma-keep/prisma node_modules/prisma \
  && mv /tmp/prisma-keep/@prisma node_modules/@prisma \
  && mkdir -p node_modules/.bin \
  && ln -sf ../prisma/build/index.js node_modules/.bin/prisma \
  && rm -rf /tmp/prisma-keep

FROM node:22-slim AS runtime

LABEL org.opencontainers.image.source="https://github.com/brombomb/swonal-ui" \
      org.opencontainers.image.description="Swonal UI sync hub, backup server, and MCP workout server for Tonal V1" \
      org.opencontainers.image.licenses="MIT"

RUN apt-get update \
  && apt-get install -y --no-install-recommends openssl ca-certificates \
  && rm -rf /var/lib/apt/lists/*

WORKDIR /app

RUN mkdir -p /data && chown -R node:node /app /data

COPY --from=builder --chown=node:node /app/package.json ./
COPY --from=builder --chown=node:node /app/node_modules ./node_modules
COPY --from=builder --chown=node:node /app/dist ./dist
COPY --from=builder --chown=node:node /app/prisma ./prisma

ENV NODE_ENV=production \
    PORT=3000 \
    DATABASE_URL="file:/data/swonal.db" \
    SWONAL_SERVER_MODE=sync-hub \
    CHECKPOINT_DISABLE=1

EXPOSE 3000

USER node

HEALTHCHECK --interval=30s --timeout=5s --start-period=15s --retries=3 \
  CMD ["node", "-e", "const port = process.env.PORT || '3000'; fetch('http://127.0.0.1:' + port + '/api/health').then((r) => process.exit(r.ok ? 0 : 1)).catch(() => process.exit(1))"]

CMD ["sh", "-c", "./node_modules/.bin/prisma db push --skip-generate && exec node dist/server/index.js"]
