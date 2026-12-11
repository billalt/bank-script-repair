#!/bin/sh
set -eu
cd "$(dirname "$0")"
case "${1:-help}" in
  up|down|restart|status|logs|test) exec ./dev.sh "$@" ;;
  demo) shift; exec uv run --project ai-platform --locked --no-dev python -B infrastructure/local/demo.py "$@" ;;
  knowledge)
    case "${2:-}" in
      prepare|index) exec uv run --project ai-platform --locked --no-dev --extra local-knowledge python -B -m repair_worker.knowledge "$2" ;;
      test) exec python3 -B infrastructure/local/knowledge_test.py ;;
      smoke) exec uv run --project ai-platform --locked --no-dev --extra local-knowledge python -B infrastructure/local/demo.py --local-knowledge ;;
      *) echo "Usage: ./run.sh knowledge prepare|smoke|index|test" >&2; exit 2 ;;
    esac
    ;;
  help|-h|--help)
    echo "Usage: ./run.sh up|down|restart|status|logs [service]|test|demo [--live-ai]|knowledge prepare|smoke|index|test|help"
    ;;
  *) echo "Unknown command. See ./run.sh help." >&2; exit 2 ;;
esac
