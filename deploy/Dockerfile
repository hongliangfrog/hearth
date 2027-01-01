# Hearth 服务镜像（多阶段构建）
FROM node:22-bookworm-slim AS build
WORKDIR /app
RUN corepack enable
# better-sqlite3 为原生模块，需要构建工具
RUN apt-get update && apt-get install -y --no-install-recommends python3 make g++ && rm -rf /var/lib/apt/lists/*
COPY package.json pnpm-workspace.yaml pnpm-lock.yaml* tsconfig.json ./
COPY packages ./packages
COPY apps ./apps
RUN pnpm install --frozen-lockfile
RUN pnpm build
RUN pnpm --filter @hearth/hearthd deploy --prod /out

FROM node:22-bookworm-slim
WORKDIR /opt/hearth
ENV NODE_ENV=production HEARTH_CONFIG_DIR=/opt/hearth/config
RUN useradd --system --home /opt/hearth hearth && mkdir -p /opt/hearth/data && chown hearth /opt/hearth/data
COPY --from=build /out ./
USER hearth
EXPOSE 8700
CMD ["node", "dist/main.js", "serve"]
