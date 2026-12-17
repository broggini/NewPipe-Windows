# SPDX-License-Identifier: GPL-3.0-or-later
# build.ps1 puts the compiled server next to this file
FROM eclipse-temurin:21-jre
RUN useradd --system --uid 10001 newpipe && mkdir /data && chown newpipe /data
COPY lib /app/lib
USER newpipe
ENV NEWPIPE_SYNC_HOST=0.0.0.0 NEWPIPE_SYNC_DATA=/data
VOLUME /data
EXPOSE 8787
ENTRYPOINT ["java", "-Xmx256m", "-cp", "/app/lib/*", "net.newpipe.sync.server.MainKt"]
