#!/bin/sh
set -eu
cd "$(dirname "$0")"
case "${1:-help}" in
  up|down|restart|status|logs|test) exec ./dev.sh "$@" ;;
  demo) shift; exec uv run --project ai-platform --locked --no-dev python -B infrastructure/local/demo.py "$@" ;;
  help|-h|--help)
    echo "Usage: ./run.sh up|down|restart|status|logs [service]|test|demo [--live-ai]|help"
    ;;
  *) echo "Unknown command. See ./run.sh help." >&2; exit 2 ;;
esac
