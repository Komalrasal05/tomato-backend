#!/usr/bin/env sh
# Build with javac against jars in $LIBS (Ubuntu: libpostgresql-jdbc-java libjackson2-databind-java). Use "mvn package" otherwise.
set -e
LIBS=${LIBS:-/usr/share/java/postgresql.jar:/usr/share/java/jackson-databind.jar:/usr/share/java/jackson-core.jar:/usr/share/java/jackson-annotations.jar}
rm -rf out && mkdir -p out
javac -d out -cp "$LIBS" $(find src -name '*.java')
cp src/main/resources/* out/
