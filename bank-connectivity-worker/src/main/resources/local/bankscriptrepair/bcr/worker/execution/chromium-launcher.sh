#!/bin/sh
set -eu
umask 077

executable=$NGWI_CHROMIUM_EXECUTABLE
registration=$NGWI_CHROMIUM_REGISTRATION
unset NGWI_CHROMIUM_EXECUTABLE NGWI_CHROMIUM_REGISTRATION

for argument in "$@"; do
    case "$argument" in
        --no-sandbox|--no-sandbox=*) exit 1 ;;
    esac
done

# Playwright detaches the browser on macOS. An exec preserves this process group.
group=$(/bin/ps -o pgid= -p "$$" | /usr/bin/tr -d '[:space:]')
[ "$group" = "$$" ]

# Publish the complete group record before Chromium can create any descendants.
temporary=$(/usr/bin/mktemp "$registration.XXXXXX")
trap '/bin/rm -f "$temporary"' EXIT
printf '%s\n' "$group" > "$temporary"
/bin/ln "$temporary" "$registration"
/bin/rm "$temporary"
trap - EXIT
exec "$executable" "$@"
