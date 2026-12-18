#!/bin/sh
# Keep first-run files, NuGet packages and temp files out of the user's profile.
set -eu
cd "$(dirname "$0")"
root=$(cd ../../.tools/server && pwd)
mkdir -p "$root/home" "$root/tmp"
exec env -i PATH="$root/dotnet:/usr/bin:/bin" HOME="$root/home" TMPDIR="$root/tmp" \
  DOTNET_ROOT="$root/dotnet" DOTNET_CLI_TELEMETRY_OPTOUT=1 DOTNET_NOLOGO=1 \
  DOTNET_CLI_WORKLOAD_UPDATE_NOTIFY_DISABLE=true \
  "$root/dotnet/dotnet" "$@"
