#!/bin/sh
set -eu
umask 077
project=$(CDPATH='' cd -- "$(dirname -- "$0")" && pwd)
tools=${TV_TOOLS:-"$project/../../../.tools/tv"}
mkdir -p "$tools/home"
tools=$(CDPATH='' cd -- "$tools" && pwd)
version=8.11.1
sha=f397b287023acdba1e9f6fc5ea72d22dd63669d59ed4a289a29b1a76eee151c6
image=ghcr.io/cirruslabs/android-sdk@sha256:54e4ef10f19c211052851736dfb783ee26935a089b06bb1f9019a311cdc38af0
archive=$tools/distribution/gradle-$version-bin.zip
if [ ! -f "$archive" ]; then
    mkdir -p "$tools/distribution"
    curl --fail --silent --show-error --location --proto '=https' --proto-redir '=https' \
        "https://services.gradle.org/distributions/gradle-$version-bin.zip" -o "$archive.part"
    mv "$archive.part" "$archive"
fi
printf '%s  %s\n' "$sha" "$archive" | sha256sum -c -
if [ ! -d "$tools/gradle-dist/gradle-$version" ]; then
    extract=$(mktemp -d "$tools/unpack.XXXXXXXX")
    unzip -q "$archive" -d "$extract"
    mkdir -p "$tools/gradle-dist"
    mv "$extract/gradle-$version" "$tools/gradle-dist/"
    rmdir "$extract"
fi
if [ "$#" -eq 0 ]; then set -- testDebugUnitTest lintDebug assembleDebug; fi
exec docker run --rm --user "$(id -u):$(id -g)" --cap-drop ALL --security-opt no-new-privileges \
    --read-only --tmpfs /tmp:exec,mode=1777 --env HOME=/home/build --env GRADLE_USER_HOME=/home/build/.gradle \
    --env JAVA_TOOL_OPTIONS=-Duser.home=/home/build \
    --volume "$tools/home:/home/build" --volume "$tools/gradle-dist/gradle-$version:/gradle:ro" \
    --volume "$project:/src" --workdir /src --entrypoint /usr/bin/java "$image" \
    -cp "/gradle/lib/gradle-gradle-cli-main-$version.jar" org.gradle.launcher.GradleMain --no-daemon "$@"
