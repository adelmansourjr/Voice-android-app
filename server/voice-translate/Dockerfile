# ---- Builder (compile TypeScript) ----
FROM node:20-slim AS builder

WORKDIR /app

COPY package.json package-lock.json* ./

# Use npm ci when a lockfile exists; otherwise fall back to npm install.
RUN if [ -f package-lock.json ]; then npm ci; else npm install; fi

COPY tsconfig.json ./
COPY src ./src

RUN npm run build \
  && npm prune --omit=dev

# ---- Runtime (Cloud Run) ----
FROM node:20-slim

RUN apt-get update \
  && apt-get install -y --no-install-recommends ffmpeg ca-certificates \
  && rm -rf /var/lib/apt/lists/*

WORKDIR /app

COPY --from=builder /app/package.json ./
COPY --from=builder /app/node_modules ./node_modules
COPY --from=builder /app/dist ./dist

ENV NODE_ENV=production
ENV PORT=8080

EXPOSE 8080

CMD ["node", "dist/index.js"]
