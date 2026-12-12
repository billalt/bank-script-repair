#!/bin/sh
set -eu
cd "$(dirname "$0")"
case "${1:-help}" in
  up|down|restart|status|logs|test) exec ./dev.sh "$@" ;;
  dashboard)
    case "${2:-up}" in
      up) case "${3:-}" in "") ./dev.sh up ;; --live-ai) ./dev.sh up --live-ai ;; *) echo "Usage: ./run.sh dashboard up [--live-ai]" >&2; exit 2 ;; esac
         python3 -B infrastructure/local/dashboard_cli.py url ;;
      url) python3 -B infrastructure/local/dashboard_cli.py url ;;
      credentials) exec python3 -B infrastructure/local/dashboard_cli.py credentials ;;
      test) (cd dashboard && npm test && npm run build); exec python3 -B infrastructure/local/dashboard_test.py ;;
      e2e) exec uv run --project ai-platform --locked --no-dev python -B infrastructure/local/demo.py ;;
      *) echo "Usage: ./run.sh dashboard [up|open|credentials|test|e2e]" >&2; exit 2 ;;
    esac
    ;;
  demo) shift; exec uv run --project ai-platform --locked --no-dev python -B infrastructure/local/demo.py "$@" ;;
  report) shift; exec python3 -B infrastructure/local/report.py "$@" ;;
  reporting)
    case "${2:-}" in
      test) python3 -B infrastructure/local/test_report.py; exec python3 -B infrastructure/local/reporting_test.py ;;
      *) echo "Usage: ./run.sh reporting test" >&2; exit 2 ;;
    esac
    ;;
  knowledge)
    case "${2:-}" in
      prepare|index) exec uv run --project ai-platform --locked --no-dev --extra local-knowledge python -B -m repair_worker.knowledge "$2" ;;
      test) exec python3 -B infrastructure/local/knowledge_test.py ;;
      smoke) exec uv run --project ai-platform --locked --no-dev --extra local-knowledge python -B infrastructure/local/demo.py --local-knowledge ;;
      *) echo "Usage: ./run.sh knowledge prepare|smoke|index|test" >&2; exit 2 ;;
    esac
    ;;
  help|-h|--help)
    echo "Usage: ./run.sh up [--live-ai]|down|restart|status|logs [service]|test|demo [--live-ai]|dashboard [up [--live-ai]|url|credentials|test|e2e]|report <incident-uuid> [--markdown]|reporting test|knowledge prepare|smoke|index|test|help"
    ;;
  *) echo "Unknown command. See ./run.sh help." >&2; exit 2 ;;
esac
