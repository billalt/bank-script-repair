#!/bin/sh
set -eu

executable=$NGWI_CHROMIUM_EXECUTABLE
unset NGWI_CHROMIUM_EXECUTABLE NGWI_CHROMIUM_REGISTRATION

for argument in "$@"; do
    case "$argument" in
        --no-sandbox|--no-sandbox=*) exit 1 ;;
    esac
done

exec "$executable" "$@"
