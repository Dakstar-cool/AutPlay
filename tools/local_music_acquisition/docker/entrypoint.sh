#!/bin/sh
set -eu
umask 077

# The worker handles TERM and INT itself. Keep it as the init process's direct child.
exec local-music-acquire "$@"
