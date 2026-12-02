#!/bin/sh

STUDIO_PATH="`dirname \"$0\"`"
DOT_STUDIO="$HOME/.studio"

# STUdio needs Java 11 or later; an older one stops with an obscure "Improperly specified VM option"
if ! command -v java >/dev/null 2>&1; then
    echo "Java est introuvable. STUdio a besoin de Java 11 ou plus récent (Java 21 conseillé) : https://adoptium.net/fr/" >&2
    exit 1
fi
JAVA_VERSION=`java -version 2>&1 | awk -F'"' '/ version /{print $2; exit}'`
JAVA_MAJOR=`echo "$JAVA_VERSION" | awk -F'[._+-]' '{ if ($1 == "1") print $2; else print $1 }'`
case "$JAVA_MAJOR" in
    ''|*[!0-9]*) ;;    # a version this script cannot read: STUdio is started anyway
    *) if [ "$JAVA_MAJOR" -lt 11 ]; then
           echo "Ce Java est trop ancien (version $JAVA_VERSION, `command -v java`) : STUdio a besoin de Java 11 ou plus récent (Java 21 conseillé) : https://adoptium.net/fr/" >&2
           exit 1
       fi ;;
esac

# Make sure the .studio subdirectories exist
if [ ! -d $DOT_STUDIO/agent ]; then mkdir -p $DOT_STUDIO/agent; fi
if [ ! -d $DOT_STUDIO/db ]; then mkdir -p $DOT_STUDIO/db; fi
if [ ! -d $DOT_STUDIO/library ]; then mkdir -p $DOT_STUDIO/library; fi

# Copy agent and metadata JARs
cp $STUDIO_PATH/agent/studio-agent-${project.version}-jar-with-dependencies.jar $DOT_STUDIO/agent/studio-agent.jar
cp $STUDIO_PATH/agent/studio-metadata-${project.version}-jar-with-dependencies.jar $DOT_STUDIO/agent/studio-metadata.jar

java -XX:MaxRAMPercentage=50 $JAVA_OPTS -Dvertx.disableDnsResolver=true -Djava.util.logging.manager=org.apache.logging.log4j.jul.LogManager -Dvertx.logger-delegate-factory-class-name=io.vertx.core.logging.Log4j2LogDelegateFactory -Dfile.encoding=UTF-8 -cp $STUDIO_PATH/${project.build.finalName}.jar:$STUDIO_PATH/lib/*:. io.vertx.core.Launcher run ${vertx.main.verticle}
