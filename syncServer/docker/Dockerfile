# SPDX-License-Identifier: GPL-3.0-or-later
# Build from the folder syncServer: docker compose -f docker/compose.yaml up -d --build
FROM node:24-alpine
RUN mkdir /data && chown node /data
COPY package.json /app/
COPY src /app/src
USER node
ENV NEWPIPE_SYNC_HOST=0.0.0.0 NEWPIPE_SYNC_DATA=/data NODE_ENV=production
VOLUME /data
EXPOSE 8787
HEALTHCHECK --interval=5m --timeout=10s CMD wget -qO- http://127.0.0.1:8787/api/v1/status || exit 1
ENTRYPOINT ["node", "--max-old-space-size=128", "/app/src/main.mjs"]
