# 15-minute interview demo

Show the protected path from a synthetic bank failure to a human-approved repair. Use the recorded managed incident for agent work, validation, approval, publication and indexing. Use a disposable profile for interactive banking. The walkthrough requires zero paid inference and creates no GitHub branches or PRs.

## Prepare before the interview

- Open the [managed transaction incident](http://127.0.0.1:18184/#/incidents/INC000000004), [GitHub PR #1](https://github.com/billalt/bank-script-repair/pull/1), [Grafana](http://127.0.0.1:13000) and [Jaeger](http://127.0.0.1:16686). Sign in privately. Keep credentials, environment files, raw responses and local logs off screen unless you have selected a sanitized view.
- Use the profile selectors below to export a backup Markdown report. The export reads existing state.

  ```sh
  DEV_PROJECT=ngwi-live-c17 DEV_STATE_DIR="$PWD/.local/ngwi-live-c17" \
    ./run.sh report INC000000004 --markdown
  ```

- Run `./run.sh demo --observability` ahead of time. Keep its `demo-report.json`, `observability-report.json` and dashboard captures under the reported `.local/ngwi-test-*/` directory. They provide a fallback for bank execution, synthetic publication, historical prompt inclusion and the eight negative controls. The isolated stack stops after the run, so its trace IDs are references for the saved reports and logs.
- Rehearse the exact banking sequence with `./run.sh transactions test` if the pinned local MiniLM model is already prepared. That isolated run records the transaction-only layout failure, the approved synthetic repair and RAG verification. Use the default demo's login evidence as the offline fallback. [Transaction regression setup](local-interactive-runbook.md#transaction-page-repair)
- For an interactive layout switch, use an already provisioned disposable profile with the original synthetic artifact active, `DEV_MANUAL_WORKFLOW=true`, `DEV_PAUSE_AI_WORKERS=true`, and `DEV_PUBLICATION_MODE=SIMULATED`. Use its dashboard as **operator**. A fresh managed `up` requires a verified Activation Ledger entry. The automated demos provision their own disposable activation. Leave the historical managed profile read-only during the walkthrough. The saved reports cover every presentation beat if an interactive profile is unavailable.

## Walkthrough

| Time | Show | Explain |
| --- | --- | --- |
| 0:00–1:00 | [Overall system diagram](system-design.md#overall-architecture) | Java runs the bank script and owns workflow authorization. Python uses verified evidence for investigation and a scoped coding decision. |
| 1:00–2:30 | In rehearsal **Banks & scripts**, select **V1** and run `mock-bank / v1`. Show two accounts and ten transactions. | This is a synthetic banking execution with the original artifact. The saved offline demo's **original extraction** stage is the fallback. |
| 2:30–4:00 | Select **Transactions** and run the same script again. Show `GET_TRANSACTIONS / SELECTOR_MISMATCH`. Open the managed incident's **Evidence** and identify `RUN000000008`. | The layout changed while the script pin stayed fixed. HintSDK evidence flows through Kafka to Snapshot Service and Incident Manager. Restore rehearsal to V1. The saved demo shows the equivalent login failure and incident flow. |
| 4:00–6:00 | On the managed incident's **Investigation** tab, open `INV000000010` and its source/evidence citations. | This is a recorded live GPT-6.2 Sol investigation. The successful dispatch had HTTP 200 and recorded 3,657 input and 556 output tokens. Reviewed findings inform the coding package. |
| 6:00–8:00 | Open coding attempt `COD000000015`, package `PKG000000010`, and candidate `REP000000004`. | The recorded live coding call made one structured, tool-free proposal. It recorded 3,027 input and 276 output tokens. The application assembled the diff against the pinned Java source. |
| 8:00–10:00 | Compare `VAL000000004` and `VAL000000005`, then compare `REP000000004` and its human-assisted successor `REP000000005`. | The original candidate passed eight stages and failed the independent **FAILURE** check with `BEHAVIOR_MISMATCH`. The human revision preserved the reviewed diagnostic selector by assigning `tableDiagnostic` to `V1Selectors.TRANSACTIONS_TABLE`. The successor passed all nine stages. |
| 10:00–11:30 | Show the persisted human approval and **PUBLISHED** record, then open real PR #1. Compare the PR head and review base. | The reviewer approved the exact candidate and run. GitHub points to `def3def84a532b939bca55fac7a016633b9acc6e` against the dedicated base at the source pin. The PR remains open and the managed script remains V1 at epoch 1. Leave all review controls untouched. |
| 11:30–12:30 | Show the recorded [MiniLM index verification](progress.md#c201--first-live-github-publication--2026-12-24) and the **Historical Knowledge** view or saved offline retrieval report. | The published successor has an eligible 384-dimensional index entry tied to the approved run. The live transaction attempts retrieved zero matches. The isolated demo shows advisory retrieval and prompt inclusion on a subsequent incident. |
| 12:30–14:00 | In Grafana open **Incident and Repair Pipeline**, **AI Budget and Token Usage**, and **RAG Performance**. In Jaeger search `ngwi / script.execute` on the interactive disposable profile or use a retained managed trace. | Show HTTP/Kafka context, linked durable stages, and the distinction between reservations, token measurements and actual charges. If earlier traces have expired, use the saved observability report and its recorded span relationships. |
| 14:00–15:00 | Open **C21 negative scenarios** in the saved report. | Authentication, infrastructure, unknown, missing, conflicting, inconsistent, ambiguous and unchanged controls were blocked with zero model calls and zero reservations. Prometheus counted bounded blocked outcomes and Jaeger showed the eligibility spans during the recorded run. |

If the managed incident now shows **AMBIGUOUS_LAYOUT** for a fresh repair, show it as a current C21 gate over the historical diagnosis. The recorded C20 findings, validation, human approval and publication remain historical facts. No new attempt is needed to explain them.

## What each piece proves

| Evidence | Scope |
| --- | --- |
| Live investigation and live coding turns | Recorded provider-backed outputs for the selected synthetic transaction case |
| Failed original candidate and successful successor | Independent validation found a concrete issue. A human-assisted revision passed a new run. |
| Real PR #1 | GitHub publication of the exact approved successor for review |
| Full offline demo and scoped regressions | Deterministic LLM responses, isolated validation and simulated publication. The default demo uses fixture embeddings. The transaction regression uses the pinned local MiniLM model. |
| Negative scenario report | Deterministic cases rejected before any reservation |
| POC limits | Local synthetic environment, bounded evidence and capture-dependent incident creation. Production availability and general live-bank repair quality were outside this verification. |

If you used an interactive disposable profile, restore V1 and stop that profile with `./run.sh down` in its own shell. Leave the managed profile running with both AI polling workers paused. [Runbook](local-interactive-runbook.md) · [System design](system-design.md) · [Agent workflow](agent-workflows.md)
