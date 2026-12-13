# ---------------------------------------------------------------------------
# FlashSeat frontend image. Two stages:
#   1. build: Node compiles the Angular app into static files (HTML/JS/CSS)
#   2. run:   nginx serves those files; no Node at runtime (smaller, fewer CVEs)
# Both base images are multi-arch (amd64 + arm64), ready for Oracle's ARM VMs in Stage 9.
# ---------------------------------------------------------------------------
FROM node:24-alpine AS build
WORKDIR /app
# Dependencies first: this layer is cached until package*.json changes,
# so editing a component doesn't re-download 290 packages.
COPY package.json package-lock.json ./
RUN npm ci --no-audit --no-fund
COPY . .
RUN npx ng build

FROM nginx:1.29-alpine
COPY nginx.conf /etc/nginx/conf.d/default.conf
COPY --from=build /app/dist/frontend/browser /usr/share/nginx/html
EXPOSE 80
