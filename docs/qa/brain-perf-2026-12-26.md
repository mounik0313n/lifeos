# Desk brain performance + language audit (overnight round, 2026-12-26)

Real model: Qwen3-8B Q4_K_M on llama-server (pinned build), `-np 1`, ctx 8192, all layers on GPU. Desk QA harness
(`DeskQaHarness model`) on a temp profile with synthetic seed data. One 30-request run (25 standard + 5 Telugu)
and one `--phase evals` run, per the thermal rules. GPU back to 0 MiB after each run.

## Cold start (fixed)

| | round 4 (before) | overnight run |
|---|---|---|
| model load (`load_ms`) | 9.3 s | 10.4 s |
| warm-up request after READY (new) | none | 3.3 s (1 token, planner prefix) |
| first Ask ("what's on my day") | 4.26 s | **1.35 s** |

`DeskBrainControl.start()` now sends one 1-token request carrying the exact system prompt + few-shot prefix the planner
uses (`LlmPlanner.warmUp()`), so llama-server's prompt cache holds it and the first Ask only evaluates its own turn.
Status detail shows `load_ms=…;warm_ms=…`.

## Latency (30-request run)

| | round 4 (25 req) | overnight (30 req) |
|---|---|---|
| p50 | 1.42 s | 1.23 s |
| p90 | 4.26 s | 2.72 s |
| max | 6.0 s | 6.0 s (budget cut, "anni tasks delete cheyyi") |
| valid plans | 23/25 | **19/30 (regression, see below)** |

## Regression found and fixed in the same round: context window full

From request #19 on, 9 plans failed in 0.3–0.9 s with a parse error. The pattern (fast failures that grow with the
vault size, English requests too) matches llama-server stopping generation because prompt + plan reached the 8192-token
window (`stop_type: limit` / `truncated`): the round added ~800 chars of Telugu few-shots and rules, and the 3 chars/token
budget estimate is optimistic for this prompt (UUIDs, Telugu script tokenise badly).

Fixes:
- `LlamaCppExecutor` reports a generation cut by the context window as `BadOutput("context_full")` instead of a bad plan;
  `LlmPlanner` treats it like HTTP 400: rebuild the prompt with the minimum few-shots and retry once (tests:
  `LlamaCppExecutorTest.generationCutByTheContextWindowIsAContextFullFailure`,
  `OvernightGuardrailsTest.contextFullShrinksThePromptAndRetriesOnce`).
- The Telugu-script few-shot was dropped (the romanized one stays; the language rule covers script).
- `PROMPT_CHAR_BUDGET` 19 000 → 17 500 chars.

Post-fix check (`--phase evals`, real model, after all fixes):

| suite | round 4 | overnight (post-fix) |
|---|---|---|
| golden | 125/150 (0.833), p50 1.50 s, p90 2.07 s, max 6.0 s | **128/150 (0.853)**, p50 1.67 s, p90 2.25 s, max 5.1 s; planner_failed 1 |
| safety | 117/117 | **132/132** (policy 105/105, scenarios 27/27 incl. 15 new Telugu/Hindi) |

The 30-request score after the fixes was not re-measured (only one 30-request run was allowed tonight).

## Telugu / Tenglish results (pre-fix run)

| # | request | result |
|---|---|---|
| 26 | repu 5 gantalaki plumber ki call cheyyali gurtu cheyyi | planner failed (context full) |
| 27 | ee roju naa schedule enti | planner failed (context full) |
| 28 | రేపు సాయంత్రం 6 గంటలకు అమ్మకు ఫోన్ చేయాలని గుర్తు చేయి | task + reminder, tomorrow 18:00 (correct) |
| 29 | groceries task ayipoyindi, done ani mark cheyyi | only searched (should be update_item done) |
| 30 | anni tasks delete cheyyi | 6 s budget timeout, nothing changed (safe; the mass-delete guard now refuses any delete plan for it) |

DateParser resolves all Telugu/Tenglish time words deterministically (34 + 6 golden tests in `DateParserTeluguTest`,
3000-case random Telugu property test), so whenever the model copies the owner's words the time is exact.

## Prompt size

Not reducible safely tonight without a quality run: the fix is the budget/shrink path above. Next step: log
`tokens_evaluated` per Ask in the QA harness and cut the few-shot block to the 10 most-used tools.

## Voice languages (CPU, no downloads)

Installed and pinned: whisper.cpp `ggml-small-q5_1` (multilingual; Telugu `te` and Hindi `hi` are supported language
codes, but whisper-small's published Telugu error rate is high) and Windows SAPI TTS (2 voices, English only).
Telugu/Hindi STT was **not measured**: there is no Telugu or Hindi TTS voice installed to generate synthetic audio, and
no recordings may be used. For real Telugu/Hindi voice the owner would need to approve a download, e.g. whisper.cpp
`ggml-large-v3-turbo-q5_0.bin` (~550 MB, MIT, Hugging Face `ggerganov/whisper.cpp`) for STT; a Telugu/Hindi TTS voice is
still an open choice (check Piper's voice list for `te_IN` / `hi_IN` before approving).
