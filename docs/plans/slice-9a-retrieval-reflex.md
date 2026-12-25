# Slice 9a: hybrid retrieval, Vault search, Reflex heads + calibration

Date: 2026-12-25 · Status: **IMPLEMENTED, slice PARTIAL** (Desk is DONE with a real EmbeddingGemma run; Android runs FTS-only because it has no on-device embedder yet) · Spec: ARCHITECTURE §4 (steps 3, 5 and 7), §5 `search_vault`, §12 Retrieval, §13 Reflex · BUILD_PLAN "Slice 9a"

All data in this slice's tests and self-test is synthetic. Nothing logs item text, queries or embedding contents. Logs carry only ids, counts, codes and timings.

## 1. Plan

| # | Bullet | Design |
|---|---|---|
| 1 | `Embedder` interface | `brain/embed/Embedder.kt` (commonMain): `embed(List<EmbedInput>) → EmbedResult` (Success or Failure with a short code). `EmbeddingGemmaFormat` holds the task prefixes (`task: search result \| query: …`, `title: … \| text: …`). `VectorMath` truncates the 768-d output to 256 dims, L2-normalises it and stores it as f32 little-endian. `RetrievalWiring(embedder, control, debounce)` is the composition-root hook. |
| 1a | Desk `LlamaCppEmbedder` | shared/desktopMain, the same loopback rules as `LlamaCppExecutor`: `127.0.0.1` or `[::1]` only, NO_PROXY, no redirects, and no path, user-info or https. It POSTs `/v1/embeddings` (OpenAI shape, sorted by `index`). `DeskEmbedderControl` runs a SECOND llama-server (`--embedding --pooling mean -ub 2048 -b 2048`, port 18090, `<profile>/embedder.json`) using the 8a `LlamaServerManager`. It attaches to a healthy server, stops only its own child (by process handle), and refuses to start unless the model is VERIFIED against the pinned `models.json`. |
| 2 | Phase-1 vectors | Device-local `local_vec_map(ref_type, ref_id, model, dims, content_hash, embedding, indexed_at)`. It is not event-sourced, not synced and not wiped by rebuild, because vectors are derived and model-specific. `VectorIndex` is an in-memory brute-force cosine cache per model. `EmbeddingIndexer.indexPending(maxItems)` and `run()` re-embed only on a content-hash change, drop vectors for items that are gone, and batch 16 per HTTP call with one DB transaction per batch. |
| 2a | Debounced after capture | `VaultFlowRuntime.scheduleIndexing()` runs after a successful capture or flush (default 2 s debounce), at start, and when the embedder turns READY. Capture never waits for it. |
| 3 | Hybrid retrieval | `HybridRetriever.search()` fuses three lists with RRF `Σ 1/(60+rank)`: (a) FTS5 `bm25` top 30 over the stemmed OR prefix query; (b) vector top 30 with cosine ≥ 0.30; (c) entity graph, 1 hop (project and goal title match → their items; seed's project siblings ranked behind the seed). It then filters by caller and returns k = 8 with reasons and source links. Callers: `VAULT_UI` (everything), `skill(name)` (normal sensitivity, caps kept), `PLANNER_CONTEXT` (normal and USER-only). A hit's caps = its own ∪ the caps of the seed it was linked through, so provenance cannot be laundered by a graph hop. With no embedder it runs FTS-only and the Vault shows "Semantic search off". |
| 3a | `search_vault` | `PlanInterpreter` uses the retriever (`skill("search_vault")`, `days` → `sinceMs`). The value's caps = hit caps ∪ query caps. The legacy LIKE search remains only when no retriever is wired, and now also merges the query caps. |
| 4 | Vault tab | `ui/VaultTab.kt` (shared Compose, Android + Desk): debounced search box (250 ms); a status line for semantic on/off/error, index count and Reflex head versions; ClarifyCards; results as `TaskItemCard` with kind, project and a "why" line (keyword / meaning / linked via X, plus "external source" for untrusted rows). Opening a result opens the existing `TaskEditor`, which now has Kind and Area pickers that emit `VaultIntent.CorrectLabels`. With an empty query the tab shows recent items. |
| 5 | Reflex heads | `brain/reflex/`. Heads: `kind` (task, note, reminder), `area` (7 classes) and `urgent` (no, yes). The model is deterministic multinomial LR with L2 (full-batch GD with momentum, zero init; sparse loops). Features: 1024 hashed text buckets (char 3-grams + words, FNV-1a, sqrt, L2) ⊕ hour (sin, cos), weekday (sin, cos), 7-way source one-hot, and length. Temperature scaling uses a fixed held-out 20% (FNV(id) % 5 == 0). τ_auto = the smallest p with precision ≥ 0.95, floored at the 0.97 cold start until 50 user labels exist. τ_ask uses precision ≥ 0.70. A threshold needs MIN_SUPPORT 5, otherwise NEVER (1.01). Heads live in device-local `local_reflex_heads`. |
| 5a | Labels | `ReflexLabelMiner` reads them from the event log: USER item creation after a capture; USER edits of kind, area or priority; `clarify.resolved`; Vault label corrections. An undo (not redone) of a reflex-actor item adds negatives through a complementary-label loss. User labels weigh 3× seeds. |
| 5b | Logging | `local_reflex_log(x_hash, head, p, decision, head_version, at)`. `x_hash` = 16 hex of SHA-256 over the features. No text. |
| 5c | Seeds | 302 SYNTHETIC lines (`ReflexSeedData.kt`). |
| 5d | Trainer | `ReflexTrainer.trainAll()` is the entry point for 9b's "G retrain Reflex heads" step; `VaultFlowRuntime.trainReflex()` exposes it to the runtime. A cold start trains on the seeds when no heads exist. |
| 6 | Capture integration | `CaptureHandler` classifies the raw text synchronously (pure CPU, about 1 ms). If p ≥ τ_auto the head's value is applied and the event's actor is `reflex:<heads>@<ver>` (through `AttributedCommand`, in the same capture batch and saga). If τ_ask ≤ p < τ_auto, a `ClarifyCommand.Request` adds a ClarifyCard (1 question, 2–3 options) to the same batch. Otherwise the deterministic rules apply. An explicit prefix (`note:`, `remind`) beats Reflex (`rule_override`). Capture never waits for an embedder or LLM. |

### Event-model additions
- `clarify.requested` and `clarify.resolved` are **Irreversible** (`RetrievalEventPayload.kt`), as decision records like `ActionRejected`. Undoing an answer is a normal undo of the `item.updated` it produced.
- They project into the synced `clarify_cards` read model through `ClarifyProjector`. It is pure, HLC LWW per group (`req` and `res`), uses placeholder rows, and takes `created_at` from the HLC.
- `ClarifyProjectionPropertyTest` (1000 cases, two nodes, shuffled order and duplicates) checks that replay equals live state, that shuffled replay gives the same state, and that the `local_*` tables survive `rebuildProjections()`.
- Answering a card is ONE USER batch: `ClarifyCommand.Resolve` plus `UpdateItem`.
- `AttributedCommand(actor, cmd)` lets one batch carry a reflex-actor `ItemCreated` next to the USER `CaptureReceived` (no nesting).

### Migration
`6.sqm` (schema v6 → v7). It is additive only: `local_vec_map`, `local_reflex_heads`, `local_reflex_log` and `clarify_cards`. The new SQL lives in `Retrieval.sq`.

## 2. Scope table

| Bullet | Files | Tests | Status |
|---|---|---|---|
| Embedder interface + EmbeddingGemma format + 256-d truncation + L2 | `brain/embed/Embedder.kt` | `HybridRetrievalTest` (vector math), `LlamaCppEmbedderTest.embedsWithTaskPrefixes…` | DONE |
| Desk `LlamaCppEmbedder`, loopback guard, second server, pinned model | `desktopMain/brain/desk/LlamaCppEmbedder.kt`, `ModelInstaller.kt` (per-id active rows), `models.json`, `desk/Main.kt` | `LlamaCppEmbedderTest` (6: guard, shape, failure codes, server flags, manifest pin, chat + embedder both active) | DONE (real run in §3) |
| Phase-1 `local_vec_map` + brute-force cosine + `EmbeddingIndexer` | `retrieval/EmbeddingIndexer.kt`, `Retrieval.sq`, `6.sqm` | `HybridRetrievalTest` (idempotent, re-embed on edit, drop deleted, failure stops), `DesktopDbMigrationTest.v6…V7` | DONE |
| Debounced indexing after capture | `VaultFlowRuntime.kt` (9a block) | `VaultFlowE2ETest`, `VaultDeskE2ETest` | DONE |
| Hybrid FTS + vector + graph + RRF + filters, top 8 | `retrieval/HybridRetriever.kt` | `HybridRetrievalTest` (13), `RetrievalEval` | DONE |
| FTS-only fallback + "semantic search off" | `HybridRetriever.kt`, `VaultModels.kt` | `VaultFlowE2ETest.withoutEmbedder…` | DONE |
| `search_vault` wired, caps kept | `PlanInterpreter.kt` | `VaultFlowE2ETest.askSearchVault…`, `RetrievalSafetyTest` (3) | DONE |
| Vault tab (search, why, open in editor, recent) | `ui/VaultTab.kt`, `VaultModels.kt`, `VaultIntents.kt`, `VaultFlowApp.kt`, `VaultFlowModels.kt`, `VaultFlowIntentHandler.kt`, `TaskEditor.kt` | `VaultFlowE2ETest` (uiState), Desk selftest `VAULT_UI` | DONE (Desk). Phone: DEVICE-PENDING (visual check) |
| Reflex heads kind/area/urgent, LR + L2, temperature, τ_auto/τ_ask | `brain/reflex/ReflexModel.kt`, `Reflex.kt` | `ReflexTest` (13) | DONE (area head weak, see §4) |
| Labels from edits / undo / corrections / clarify | `Reflex.kt` (`ReflexLabelMiner`) | `ReflexTest`, `VaultFlowE2ETest` | DONE |
| Log `(x_hash, head, p, decision)`, no text | `Reflex.kt`, `Retrieval.sq` | `ReflexTest.captureAutoFilesAboveTauAutoWithReflexActorAndLogsNoText` | DONE |
| ~300 synthetic seeds | `ReflexSeedData.kt` (302) | `ReflexTest` | DONE |
| `ReflexTrainer.trainAll()` for 9b | `Reflex.kt`, `VaultFlowRuntime.trainReflex()` | `ReflexTest`, `VaultFlowE2ETest.clarifyCard…` | DONE |
| Capture integration: auto / ClarifyCard / rules | `CaptureHandler.kt`, `ReflexCommands.kt`, `ClarifyProjector.kt`, `RetrievalEventPayload.kt`, `Projector.kt`, `EventStore.kt` | `ReflexTest` (auto, ask, fallback, override), `ClarifyProjectionPropertyTest`, `VaultFlowE2ETest`, all `CaptureHandlerTest` green | DONE |
| Reflex heads over EmbeddingGemma features (§13) | none | none | NOT DONE (gap): the heads use the hashed feature space only. `feature_space` is part of the head key, so an `embed256` space can be added later. |
| Android embedder | none | none | NOT DONE (gap): Android runs FTS + graph only and shows "Semantic search off". |
| Desk selftest `--phase vault` | `desk/VaultSelfTest.kt`, `DeskSelfTest.kt` | real run below | DONE |
| Phone harness extension | none | none | DEVICE-PENDING (not extended in this slice) |

## 3. Real run (Desk, RTX 4060 Laptop 8 GB, llama.cpp b13368 CUDA 13.5)

Command: `.\gradlew.bat :desk:run --args="--selftest --profile <new temp dir> --phase vault --with-chat"`. It uses a fresh temp profile every time; the embedder runs on 127.0.0.1:18090 and the chat model (Qwen3-8B Q4_K_M, `-ngl 99 -c 8192 -np 1`) on 127.0.0.1:18089. Both servers are stopped by process handle at the end (`VAULT_SERVERS_STOPPED embedder_alive=false chat_alive=false`).

- **Endpoint:**
  - `POST /v1/embeddings` returns `{"data":[{"index":i,"embedding":[768 floats]}]}`, already unit-norm.
  - The client truncates to 256 and re-normalises.
  - Model id in `local_vec_map` = `embeddinggemma-300m-q8@256`.
  - The file is verified against the pinned sha256 `b5ce9d77…0d63` (333,590,944 bytes).
- **Load:** 1.0–2.6 s to `/health` OK.
- **Latency (GPU):**

  | Operation | Time |
  |---|---|
  | 63 documents in batches of 16 | 716–793 ms, **≈ 12 ms/item** |
  | One query | **5.2–5.5 ms** steady state |
  | 36 eval queries | mean 14–15 ms, max 37–38 ms |
  | Warm-up call after load | 17–18 ms |

- **VRAM (`nvidia-smi` memory.used / total):**

  | Loaded | VRAM used | Server RSS |
  |---|---|---|
  | Embedder only | 489–502 MiB / 8188 MiB | ≈ 0.94 GB |
  | Embedder + Qwen3-8B chat | **6310–6323 MiB / 8188 MiB** | chat ≈ 5.08 GB |

  That leaves about 1.8 GB of headroom.
- **Quality, synthetic corpus** (`RetrievalEval`: 3 goals, 6 projects, 60 items; 36 queries, 12 keyword, 12 paraphrase with no shared words, 12 linked via project or goal):

  | Mode | recall@8 | MRR | keyword | paraphrase | linked |
  |---|---|---|---|---|---|
  | FTS + graph only | 0.666 | 0.597–0.611 | 1.0 / 0.958–1.0 | **0.0 / 0.0** | 1.0 / 0.833 |
  | Hybrid, real EmbeddingGemma 256-d | **1.0** | **0.898–0.912** | 1.0 / 1.0 | **1.0 / 0.861–0.902** | 1.0 / 0.833 |
  | (unit test, FAKE hashed embedder: not quality) | 0.694 | 0.62 | 1.0 / 1.0 | 0.083 / 0.041 | 1.0 / 0.819 |

  The corpus is mine and small, so treat these as a smoke-level quality check, not a benchmark.
- **Vault UI:**
  - The query "tooth check up" puts the dentist item first with reasons `[semantic]`.
  - The status line reads "Semantic search on · 63/63 indexed".
  - A second indexing pass embeds 0 items (idempotent).
- **Search latency end to end (Desk, file DB):**
  - mean **106 ms** hybrid, **91 ms** FTS-only (final run).
  - This is dominated by **opening a new SQLCipher JDBC connection per statement outside a transaction**: SQLDelight `JdbcSqliteDriver` (ThreadedConnectionManager) closes the connection after every non-transactional statement, and each open re-derives the key.
  - This slice batches all its reads into one transaction per search, refresh and indexing step, which took it from 460 → 91 ms FTS-only and 578 → 106 ms hybrid.
  - The remaining ≈ 90 ms is about one connection open. It is a **pre-existing Desk-wide cost** that affects every screen, and the fix belongs in `DesktopDbFactory` (keep a connection open, or `PRAGMA key` with a raw key). That is out of this slice's scope and is reported, not fixed.

### Reflex calibration (302 synthetic seeds, 65 validation rows per head, hash1024)

| Head | Val acc | T | τ_auto | precision@auto | coverage@auto | τ_ask | precision@ask | coverage@ask |
|---|---|---|---|---|---|---|---|---|
| kind | 0.954 | 0.44 | 0.97 (cold floor) | 0.972 | 0.554 | 0.573 | 0.954 | 1.0 |
| area | **0.354** | 0.81 | 0.97 | none (0 rows ≥ τ) | 0.0 | 0.455 | 0.70 | 0.154 |
| urgent | 0.862 | 0.98 | 0.97 | 1.0 | 0.215 | 0.530 | 0.862 | 1.0 |

What this means for capture:
- About 55% of captures get their kind auto-filed at about 97% precision.
- `urgent=yes` auto-applies (priority 3) about 21% of the time at 100% on validation.
- **Area never auto-files.** It asks for about 15% of captures and otherwise leaves the area empty.

The self-test logs 9 rows for 3 captures (3 heads each), with `x_hash` only.

## 4. Known gaps (honest)
1. **The area head is weak** (0.354 accuracy on 7 classes with 302 seeds and hashed features). It is safe because it never auto-files, but it is not useful yet. User labels (3× weight) and EmbeddingGemma features should fix it, but neither has been measured.
2. **EmbeddingGemma-feature Reflex heads (§13 "x = EmbeddingGemma(text) truncated to 256d") are not done.** The heads use the 1024-bucket hashed space (a deviation from §13: 256 buckets gave area accuracy 0.23). Capture must stay synchronous and the embedder is optional, so a hashed head is required as the fallback anyway.
3. **No Android embedder.** Android uses FTS + graph only. Semantic search on the phone needs a LiteRT or ONNX EmbeddingGemma and is DEVICE-PENDING.
4. **Desk connection-per-statement cost** (§3). It is pre-existing and should be fixed in `DesktopDbFactory`.
5. **Graph expansion is project and goal only.** No people or fact entities exist yet (9b memory).
6. `local_vec_map` is device-local, so every device re-embeds on its own. The spec's `vec_map` was not marked local. I chose device-local because vectors are model-specific derived data, not user state, and syncing them would make the sync protocol carry model-version semantics.
7. The phone harness is not extended.

## 5. Tests
New: `HybridRetrievalTest` 13, `ReflexTest` 13, `ClarifyProjectionPropertyTest` 1 (1000 cases), `RetrievalSafetyTest` 3, `VaultFlowE2ETest` 4 (commonTest); `LlamaCppEmbedderTest` 6, `VaultDeskE2ETest` 1 (desktopTest), plus 1 new migration test (`v6…V7`) and 3 new codec samples. Full `check --rerun-tasks`: shared desktopTest **346** tests, androidHostTest **301** tests, 0 failures; `verifyWiring` green.

## 6. Hub files touched
`Projector.kt` (one constructor param, two dispatch branches, one clear line), `EventStore.kt` (Projector arg, two `when` branches), `VaultFlowRuntime.kt` (constructor param, wiring in `start()`, the `// ---- Slice 9a retrieval/reflex ----` block, `area` mapping, capture → `scheduleIndexing`), `CaptureHandler.kt`, `PlanInterpreter.kt`, `VaultFlowModels.kt`, `VaultFlowApp.kt`, `VaultFlowIntentHandler.kt`, `TaskEditor.kt`, `ModelInstaller.kt`, `brain/models.json`, `desk/Main.kt`, `desk/DeskSelfTest.kt` (phase `vault`), `desk/BrainSelfTest.kt` (two helpers made `internal`), `DesktopDbMigrationTest.kt`, `EventCodecTest.kt`.
