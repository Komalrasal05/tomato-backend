#!/usr/bin/env sh
# Needs DATABASE_URL, DATABASE_USER, DATABASE_PASSWORD (a disposable database: it is truncated) and a disposable Redis.
set -e
LIBS=${LIBS:-/usr/share/java/postgresql.jar:/usr/share/java/jackson-databind.jar:/usr/share/java/jackson-core.jar:/usr/share/java/jackson-annotations.jar}
sh scripts/build.sh
java -Dsun.net.httpserver.nodelay=true -cp "out:$LIBS" tomato.IntegrationTest
