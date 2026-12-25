#!/bin/sh
set -eu
cd "$(dirname "$0")"
case "${1:-help}" in
  up|down|restart|status|logs|test) exec ./dev.sh "$@" ;;
  script)
    case "${2:-}" in
      activate) [ "$#" -eq 4 ] && [ "${3:-}" = "--revision" ] || { echo "Usage: ./run.sh script activate --revision <64-character-artifact-digest>" >&2; exit 2; }
             exec ./dev.sh activate --revision "$4" ;;
      *) echo "Usage: ./run.sh script activate --revision <64-character-artifact-digest>" >&2; exit 2 ;;
    esac
    ;;
  dashboard)
    case "${2:-up}" in
      up) case "${3:-}" in "") ./dev.sh up ;; --live-ai) ./dev.sh up --live-ai ;; *) echo "Usage: ./run.sh dashboard up [--live-ai]" >&2; exit 2 ;; esac
         python3 -B infrastructure/local/dashboard_cli.py url ;;
      url) python3 -B infrastructure/local/dashboard_cli.py url ;;
      credentials) exec python3 -B infrastructure/local/dashboard_cli.py credentials ;;
      test) (cd dashboard && npm test && npm run build); exec python3 -B infrastructure/local/dashboard_test.py ;;
      e2e) exec uv run --project ai-platform --locked --no-dev python -B infrastructure/local/demo.py ;;
      *) echo "Usage: ./run.sh dashboard [up [--live-ai] | url | credentials | test | e2e]" >&2; exit 2 ;;
    esac
    ;;
  accounts)
    [ "${2:-}" = "test" ] || { echo "Usage: ./run.sh accounts test" >&2; exit 2; }
    python3 -B infrastructure/local/test_parser_fixture.py
    exec uv run --project ai-platform --locked --no-dev python -B infrastructure/local/accounts_test.py
    ;;
  publication)
    case "${2:-}" in
      test)
        PYTHONPATH=infrastructure/local uv run --project ai-platform --locked --no-dev python -B -m unittest \
          infrastructure.local.test_dev.LifecycleTest.test_paused_live_workers_keep_stored_budget_without_provider_credentials
        exec uv run --project ai-platform --locked --no-dev python -B -m unittest discover -s infrastructure/review/tests -p 'test_*.py'
        ;;
      integration-test) exec uv run --project ai-platform --locked --no-dev --extra local-knowledge python -B infrastructure/local/transactions_test.py --mock-github ;;
      *) echo "Usage: ./run.sh publication test|integration-test" >&2; exit 2 ;;
    esac
    ;;
  classification)
    case "${2:-}" in
      test) exec ./mvnw -B -pl incident-manager,bank-connectivity-runtime -am \
        -Dtest=FailureTriageTest,FailureContextDeliveryTest,ReleaseEvidenceTest \
        -Dsurefire.failIfNoSpecifiedTests=false test ;;
      integration-test) exec ./run.sh demo --observability ;;
      *) echo "Usage: ./run.sh classification test|integration-test" >&2; exit 2 ;;
    esac
    ;;
  transactions)
    [ "${2:-}" = "test" ] || { echo "Usage: ./run.sh transactions test" >&2; exit 2; }
    exec uv run --project ai-platform --locked --no-dev --extra local-knowledge python -B infrastructure/local/transactions_test.py
    ;;
  demo)
    if [ "${2:-}" = guide ]; then
      [ "$#" -eq 2 ] || { echo "Usage: ./run.sh demo guide" >&2; exit 2; }
      exec cat docs/interview-demo.md
    fi
    shift
    exec uv run --project ai-platform --locked --no-dev python -B infrastructure/local/demo.py "$@"
    ;;
  report) shift; exec python3 -B infrastructure/local/report.py "$@" ;;
  observability)
    [ "${2:-}" = "test" ] || { echo "Usage: ./run.sh observability test" >&2; exit 2; }
    exec uv run --project ai-platform --locked --no-dev python -B -m unittest discover -s ai-platform/tests -p test_telemetry.py
    ;;
  operational-ids)
    [ "${2:-}" = "test" ] || { echo "Usage: ./run.sh operational-ids test" >&2; exit 2; }
    exec python3 -B infrastructure/local/operational_ids_test.py
    ;;
  reporting)
    case "${2:-}" in
      test) python3 -B infrastructure/local/test_report.py; exec python3 -B infrastructure/local/reporting_test.py ;;
      *) echo "Usage: ./run.sh reporting test" >&2; exit 2 ;;
    esac
    ;;
  validation)
    case "${2:-}" in
      reference) shift 2; PYTHONPATH=infrastructure/validation exec uv run --project ai-platform --locked --no-dev python -B infrastructure/validation/tests/reference.py "$@" ;;
      test) PYTHONPATH=infrastructure/validation exec uv run --project ai-platform --locked --no-dev python -B -m unittest discover -s infrastructure/validation/tests ;;
      *) echo "Usage: ./run.sh validation reference <pinned-manifest> <java-image>|test" >&2; exit 2 ;;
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
  investigation)
    case "${2:-}" in
      test)
        if [ -x ai-platform/.venv/bin/python ]; then
          ai-platform/.venv/bin/python -B -m unittest discover -s ai-platform/tests -p 'test_investigation*.py'
          ai-platform/.venv/bin/python -B -m unittest discover -s ai-platform/tests -p test_provider.py
          ai-platform/.venv/bin/python -B -m unittest discover -s ai-platform/tests -p test_java_repair.py
          ai-platform/.venv/bin/python -B -m unittest discover -s ai-platform/tests -p test_knowledge.py
          PYTHONPATH=ai-platform/src:infrastructure/local:ai-platform/tests ai-platform/.venv/bin/python -B -m unittest discover -s infrastructure/local -p test_demo.py
          PYTHONPATH=ai-platform/src:infrastructure/local ai-platform/.venv/bin/python -B -m unittest discover -s infrastructure/local -p test_demo_models.py
          PYTHONPATH=infrastructure/local python3 -B -m unittest infrastructure.local.test_dev.ArtifactTest.test_candidate_publish_can_preserve_catalog_selection infrastructure.local.test_dev.LifecycleTest.test_platform_selects_active_ledger_artifact_not_new_build_candidate infrastructure.local.test_dev.LifecycleTest.test_managed_selection_fails_closed_for_digest_mismatch_tampering_or_missing_attestation infrastructure.local.test_dev.LifecycleTest.test_managed_startup_rejects_partial_activation_before_starting_services infrastructure.local.test_dev.LifecycleTest.test_explicit_script_activation_is_separate_from_startup infrastructure.local.test_dev.LifecycleTest.test_explicit_activation_rejects_candidate_without_existing_source_attestation infrastructure.local.test_dev.LifecycleTest.test_live_ai_workers_share_the_explicit_local_embedding_configuration infrastructure.local.test_dev.LifecycleTest.test_live_workers_reuse_prepared_embedding_directory_and_persist_it infrastructure.local.test_dev.LifecycleTest.test_offline_workers_keep_fake_embeddings_even_with_local_path_configured infrastructure.local.test_dev.LifecycleTest.test_embedding_directory_is_the_prepared_model_directory
          PYTHONPATH=infrastructure/local python3 -B -m unittest infrastructure.local.test_dev.LifecycleTest.test_live_budget_is_persisted_and_applied_to_both_agents_and_shared_ledger infrastructure.local.test_dev.LifecycleTest.test_live_budget_configuration_survives_restart_from_managed_state
        else
          (cd ai-platform && uv run --locked --no-dev python -B -m unittest discover -s tests -p 'test_investigation*.py')
          (cd ai-platform && uv run --locked --no-dev python -B -m unittest discover -s tests -p test_provider.py)
          (cd ai-platform && uv run --locked --no-dev python -B -m unittest discover -s tests -p test_java_repair.py)
          (cd ai-platform && uv run --locked --no-dev python -B -m unittest discover -s tests -p test_knowledge.py)
          PYTHONPATH=ai-platform/src:infrastructure/local:ai-platform/tests uv run --project ai-platform --locked --no-dev python -B -m unittest discover -s infrastructure/local -p test_demo.py
          PYTHONPATH=ai-platform/src:infrastructure/local uv run --project ai-platform --locked --no-dev python -B -m unittest discover -s infrastructure/local -p test_demo_models.py
          PYTHONPATH=infrastructure/local python3 -B -m unittest infrastructure.local.test_dev.ArtifactTest.test_candidate_publish_can_preserve_catalog_selection infrastructure.local.test_dev.LifecycleTest.test_platform_selects_active_ledger_artifact_not_new_build_candidate infrastructure.local.test_dev.LifecycleTest.test_managed_selection_fails_closed_for_digest_mismatch_tampering_or_missing_attestation infrastructure.local.test_dev.LifecycleTest.test_managed_startup_rejects_partial_activation_before_starting_services infrastructure.local.test_dev.LifecycleTest.test_explicit_script_activation_is_separate_from_startup infrastructure.local.test_dev.LifecycleTest.test_explicit_activation_rejects_candidate_without_existing_source_attestation infrastructure.local.test_dev.LifecycleTest.test_live_ai_workers_share_the_explicit_local_embedding_configuration infrastructure.local.test_dev.LifecycleTest.test_live_workers_reuse_prepared_embedding_directory_and_persist_it infrastructure.local.test_dev.LifecycleTest.test_offline_workers_keep_fake_embeddings_even_with_local_path_configured infrastructure.local.test_dev.LifecycleTest.test_embedding_directory_is_the_prepared_model_directory
          PYTHONPATH=infrastructure/local python3 -B -m unittest infrastructure.local.test_dev.LifecycleTest.test_live_budget_is_persisted_and_applied_to_both_agents_and_shared_ledger infrastructure.local.test_dev.LifecycleTest.test_live_budget_configuration_survives_restart_from_managed_state
        fi
        ./mvnw -B -pl incident-manager -am -Dtest=CodingTaskPackageTest,ParserCompatibilityTest,RepairRequirementsTest,InvestigationSourceDiscoveryTest,InvestigationContractTest,InvestigationReviewTest,SharedAiBudgetTest,RepairQueueBudgetTest \
          -Dsurefire.failIfNoSpecifiedTests=false test
        ./run.sh dashboard test
        exec python3 -B infrastructure/local/investigation_retry_test.py
        ;;
      transport-test) exec python3 -B infrastructure/local/investigation_retry_test.py --transport-only ;;
      replay-package)
        : "${CODING_REPLAY_INPUT:?Set CODING_REPLAY_INPUT to the private replay input}"
        : "${CODING_REPLAY_OUTPUT:?Set CODING_REPLAY_OUTPUT to the private replay output}"
        umask 077
        exec ./mvnw -B -pl incident-manager -am -Dtest=CodingPreparationReplayTest -Dsurefire.failIfNoSpecifiedTests=false test
        ;;
      *) echo "Usage: ./run.sh investigation test|transport-test|replay-package" >&2; exit 2 ;;
    esac
    ;;
  help|-h|--help)
    cat <<'EOF'
Usage: ./run.sh <command> [options]
  up [--rebuild] [--live-ai] [--observability]
  down | status | logs [service]
  restart [--observability] | test [--observability]
  script activate --revision <64-character-artifact-digest>
  dashboard [up [--live-ai] | url | credentials | test | e2e]
  demo [--observability | --live-ai] [--local-knowledge]
  demo guide
  report <incident-id-or-uuid> [--markdown]
  accounts test | transactions test
  publication {test|integration-test}
  classification {test|integration-test}
  validation reference <pinned-manifest> <java-image>
  validation test
  knowledge {prepare|smoke|index|test}
  investigation {test|transport-test|replay-package}
  observability test | operational-ids test | reporting test
  help | -h | --help

Full reference: docs/run-sh-reference.md
EOF
    ;;
  *) echo "Unknown command. See ./run.sh help." >&2; exit 2 ;;
esac
