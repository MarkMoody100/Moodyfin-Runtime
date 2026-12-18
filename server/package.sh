#!/bin/sh
# Package an already-tested Release build, never the host or its dependencies.
set -eu
cd "$(dirname "$0")"
output=Moodyfin.Plugin/bin/Release/net10.0
mkdir -p artifacts
work=$(mktemp -d artifacts/package.XXXXXXXX)
trap 'rm -f "$work/plugin.zip"; rmdir "$work"' EXIT
zip -Xjq "$work/plugin.zip" "$output/Moodyfin.Plugin.dll" "$output/Moodyfin.Application.dll" "$output/Moodyfin.JellyfinCompat.dll" -MM
unzip -t "$work/plugin.zip"
file=Moodyfin_0.1.0.0.zip
mv -f "$work/plugin.zip" "artifacts/$file"
(cd artifacts && sha256sum "$file" > "$file.sha256" && sha256sum -c "$file.sha256")
