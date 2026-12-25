# Latest local model stack for English / Telugu / Hindi (research, 2026-12-25)

Research only. Nothing was downloaded, built or benchmarked. Speed figures marked **est.** are
bandwidth arithmetic, not measurements. Every external claim has a source URL. "Evidence thin"
means what it says.

## 0. Baseline (what the repo uses today)

| Slot | Today | Where pinned / wired |
|---|---|---|
| Desk planner LLM | Qwen3-8B Q4_K_M (5,027,783,488 B) on llama.cpp b13368 CUDA 13.5, thinking disabled with a pre-filled empty `<think>` block, **GBNF-constrained plan output already on** | `shared/src/desktopMain/resources/brain/models.json`, `brain/desk/LlamaCppExecutor.kt` (`Qwen3ChatMl`), `brain/desk/LlamaServerManager.kt`, `brain/PlanGrammar.kt` |
| Embeddings | EmbeddingGemma-300M Q8_0 (Desk only; phone is FTS + graph only) | same `models.json`, `brain/desk/LlamaCppEmbedder.kt`, `brain/embed/Embedder.kt` |
| Phone LLM | planned Gemma 4 E2B/E4B via LiteRT-LM (not built) | HANDOFF §4b item 2 |
| Desk STT | whisper.cpp b5907 CPU, `ggml-small-q5_1.bin`, `-l auto` | `resources/voice/voice-models.json`, `voice/desk/WhisperCppStt.kt` |
| Desk VAD | Silero v5.1.2 (whisper.cpp ggml) | `voice-models.json` |
| Desk TTS | Windows SAPI (English voices only); `PiperTts` adapter exists but unpinned | `desk/SapiTts.kt`, `voice/desk/PiperTts.kt` |
| Phone voice | not built | HANDOFF §4b item 9 |

Hardware checked: `nvidia-smi` reports **NVIDIA GeForce RTX 4060 Laptop GPU, 8188 MiB**. The laptop has 16 GB RAM. Windows usually
keeps about 0.3–0.6 GB of VRAM for the desktop, so the practical budget is about 7.5 GB.

**Key finding outside the models:** `shared/src/commonMain` contains no Telugu at all. `capture/DateParser.kt`, `voice/VoiceRouter.kt` and
`brain/reflex/ReflexSeedData.kt` handle English and Hinglish only (`kal`, `5 baje`, `yaad dila`) and have nothing for `repu`, `ellundi` or
Telugu script. On Telugu input, the current whisper-small model scores **169.7 % WER on FLEURS Telugu** (table in §4). Today's stack is
effectively unusable for Telugu at both the model layer and the deterministic layer.

---

## 1. Desk planner LLM (must fit 8 GB VRAM, do JSON / tool use)

Ruled out on size: Qwen4-35B-A3B (the only open Qwen4, released 3–4 Dec 2026; 60 GB FP8) ([vdf.ai](https://vdf.ai/blog/qwen-4/),
[onthewire](https://onthewire.ai/article/alibaba-s-qwen-team-releases-qwen4-35b-a3b-open-weights-under-apache-2-0)), Qwen3.6-27B/35B-A3B
([NYU RITS](https://rits.shanghai.nyu.edu/ai/qwen3-6-35b-a3b-alibaba-open-sources-a-frontier-class-agentic-coder/)), Gemma 4 26B-A4B/31B, and
Sarvam 30B/105B ([Sarvam](https://www.sarvam.ai/blogs/sarvam-30b-105b)). At Q4 their files are far larger than 8 GB of VRAM, and
offloading experts would eat most of the 16 GB system RAM. Alibaba says smaller Qwen4 open models are coming "soon", with no date. Watch for them.

| | **A: Qwen3.5-9B** | **B: Gemma 4 12B (QAT)** | Baseline: Qwen3-8B |
|---|---|---|---|
| File | `Qwen3.5-9B-Q4_K_M.gguf` (unsloth) | `gemma-4-12B-it-qat-UD-Q4_K_XL.gguf` (unsloth) | `Qwen3-8B-Q4_K_M.gguf` |
| Size / sha256 | 5,680,522,464 B / `03b74727a860a56338e042c4420bb3f04b2fec5734175f4cb9fa853daf52b7e8` | 6,716,356,800 B / `90fd44e29e0d7cffeb0fd00dc73cfdab9ed0b0e95306ecf7821ea634c940c370` | 5,027,783,488 B (pinned) |
| License | Apache-2.0 | Apache-2.0 | Apache-2.0 |
| Released | Feb–Mar 2026 | 2026 (12B card added after the April launch) | 2025 |
| Arch | Hybrid: 3 Gated DeltaNet layers to 1 Gated Attention layer, 32 layers; 262k context; multimodal (text-only use needs no mmproj) | Dense 11.95B, 256k context, text+image+audio; ships an MTP draft head (`mtp-gemma-4-12B-it.gguf`, 253,708,800 B) | Dense |
| Tool use | BFCL-V4 **66.1**, TAU2 **79.1**, IFEval 91.5 (model card) | Tau2 **69.0**, MMMLU 83.4 (model card) | Docker's 2025 eval rated Qwen3-8B the best local tool caller it tested |
| Multilingual | 201 languages and dialects; MMMLU 81.2, INCLUDE 75.6, WMT24++ 72.6 | Pre-trained on 140+ languages, 35+ "out of the box" | 119 languages |
| Telugu / Tenglish evidence | **Thin.** No Telugu score at 9B. In romanized Kannada, a larger sibling (Qwen3.5-35B) collapsed to English-only output in 16.2 % of responses (arXiv 2611.09085), which is a Tenglish risk. A community count puts tokenizer fertility at about 4.19 tokens per Indic word (attribution uncertain). | **Thin at 12B, better for the family.** Gemma-4-31B is the strongest open model in VakyArth (Indic pragmatics) and beats Sarvam 30B in every language of IndicQuest v2. Those results are for the 31B, not the 12B. | TeluguEval (LoResLM 2026): English-centric 8B models lose 30–40 points in Telugu |
| VRAM fit (est.) | about 6.3–6.6 GB at 8k context; only 8 of 32 layers keep a KV cache, so context is cheap. Leaves room for the embedder. | about 7.3–7.6 GB at 4–8k: **borderline**. The embedder must move to CPU, or lower `-ngl` by a few layers. | about 5.8 GB |
| Decode speed (est.) | about 28–34 tok/s (~256 GB/s ÷ 5.7 GB × ~0.7). One site reports 46 tok/s on a desktop RTX 5060 at Q4_K_M ([llmrun](https://llmrun.dev/use/tool-use?featured=0&vram=8)). | about 24–28 tok/s; perhaps 1.3–1.8× that with the MTP head (unverified on this card) | about 33–38 tok/s |
| Drop-in? | Nearly. ChatML with `<think>` tags; thinking is on by default and is turned off by the same empty-think prefill `Qwen3ChatMl` already uses (verify against the GGUF's chat template). Native tool-call format changed to `qwen3_coder`, which does not matter here because plans use GBNF, not native tool calls. | No. Needs a new `PromptTemplate` built from the model's `chat_template.jinja`. | — |

Sources: [Qwen3.5-9B card](https://huggingface.co/Qwen/Qwen3.5-9B), [unsloth Qwen3.5-9B GGUF tree](https://huggingface.co/api/models/unsloth/Qwen3.5-9B-GGUF/tree/main),
[Gemma 4 model card](https://gemma.ai/models/gemma-4/model-card/), [unsloth gemma-4-12B QAT tree](https://huggingface.co/api/models/unsloth/gemma-4-12B-it-qat-GGUF/tree/main),
[Docker tool-calling eval](https://www.docker.com/blog/local-llm-tool-calling-a-practical-evaluation/), [TeluguEval](https://aclanthology.org/2026.loreslm-1.20),
[arXiv 2611.09085](https://arxiv.org/abs/2611.09085), [VakyArth arXiv 2609.01788](https://arxiv.org/pdf/2609.01788), [IndicQuest v2 arXiv 2608.15535](https://arxiv.org/pdf/2608.15535),
[Indic tokenizer table (community)](https://arxiv.org/pdf/2611.13058).

**Recommendation: SWITCH candidate Qwen3.5-9B, gated by our own eval.** It has the best published tool-use numbers of anything that fits
the card, it is almost a drop-in replacement, and it leaves VRAM free for the embedder. **Keep Qwen3-8B pinned as rollback.** The
9c self-update pipeline already treats "new model file" as a candidate that goes through golden, regression and safety, then shadow and canary.
Use that pipeline rather than a hand swap. **A/B Gemma 4 12B only on Telugu and Tenglish quality.** If it clearly wins Telugu replies, it
becomes the reply model, at the cost of tight VRAM. No public benchmark settles Telugu at this size, so the decision has to come from about
40 synthetic Telugu, Tenglish and Hinglish cases added to the golden set (see §8).

## 2. Phone LLM (LiteRT-LM)

LiteRT-LM is current: v0.21.0 shipped on 17 Dec 2026. It adds LLGuidance as the default tool-calling constraint engine, Gemma 4 MTP and int8 KV
on GPU, and Qwen4 support ([releases](https://github.com/google-ai-edge/LiteRT-LM/releases), [repo](https://github.com/google-ai-edge/LiteRT-LM)). The
README does **not** show whether arbitrary JSON-schema or grammar constraints reach Kotlin user code. Today they are documented only for
tool calling. The phone therefore cannot assume GBNF-equivalent plan validity yet.

| | **A: Gemma 4 E2B-it (keep, default)** | **B: Gemma 4 E4B-it (keep, quality)** | Alt: Qwen3.5-4B |
|---|---|---|---|
| Files | `gemma-4-E2B-it.litertlm` 2,481,831,936 B, sha `3bbd6af6e175fec302cf1a0ebbbf13a0dd15a446215e20abec980042d9f27415`; GPU build `gemma-4-E2B-it-gpu.litertlm` 2,386,877,044 B, sha `3128b3d7ac7f261fce24d69fb25f1c6138be9abda54f54d6693c759564121396` | `gemma-4-E4B-it.litertlm` 3,486,040,064 B, sha `5fe10535721076d52470ace26f54952b1648fbbaf5e56f707e5432a74dc5bd1d`; GPU build 3,357,796,980 B, sha `06ae3ca30bb4d7f98b4a34444cf67d31ce822d71af91de7ad5b3f808d4508e2a` | `Qwen3.5-4B_mixed_int4.litertlm` 2,754,166,784 B, sha `878e5d1926ecc4930e24c62de43a7038edeeb0c57446231086b139892984a5fd` |
| License | Apache-2.0, **no gating shown** on the litert-community repo | Apache-2.0 | Apache-2.0 |
| Quality | MMMLU 67.4, Tau2 24.5 | MMMLU 76.6, Tau2 42.2 | TAU2 79.9, BFCL-V4 50.3 |
| Speed (published) | S26 Ultra GPU: prefill 3,808 tok/s, decode 52 tok/s, TTFT 0.3 s, about 0.7 GB CPU RAM; decode reaches 66–92 tok/s with speculative decoding | not on card; roughly half of E2B (est.) | not checked |
| Audio in | Yes, ASR, 30 s max (languages not listed) | Yes | No |

Sources: [E2B card + benchmarks](https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm), [E2B tree](https://huggingface.co/api/models/litert-community/gemma-4-E2B-it-litert-lm/tree/main),
[E4B tree](https://huggingface.co/api/models/litert-community/gemma-4-E4B-it-litert-lm/tree/main), [Qwen3.5-4B tree](https://huggingface.co/api/models/litert-community/Qwen3.5-4B/tree/main), [Gemma 4 card](https://gemma.ai/models/gemma-4/model-card/).

**Recommendation: KEEP the Gemma 4 E2B default with E4B as the quality option.** Gemma is the stronger family for Indic languages (§1), shares a family with
EmbeddingGemma 2, and has the most mature LiteRT builds. The OnePlus 13 is a Snapdragon 8 Elite. The benchmark device, the S26 Ultra, is a
newer generation, so expect lower numbers (est. 60–80 %). Measure on the phone. Qwen3.5-4B has much better Tau2, so keep it as an eval-gated
alternative if E2B/E4B plans fail the static checker too often. **HANDOFF's "Gemma license acceptance (OWNER-PENDING)" looks moot.** Gemma 4 is
Apache-2.0 and the repo shows no gate. Confirm when downloading.

## 3. Multilingual embeddings

| | **Keep: EmbeddingGemma-300M** | **A: EmbeddingGemma 2 (text 270M)** | B: jina-embeddings-v5-text-small |
|---|---|---|---|
| Released | Sep 2025 | 6 Oct 2026 | Feb 2026 |
| License | Gemma terms | Apache-2.0 | **CC BY-NC 4.0** (fine for personal use, not commercial) |
| Multilingual | MMTEB(Multilingual v2) ≈ 61.1 ([paper](https://arxiv.org/abs/2509.20354)) | "matches" EG1 multilingual; 61.4 at 768d in the paper; 8K context; Matryoshka 768/512/256/128 | MMTEB **67.0** (vendor-reported); 119 languages via the Qwen3 tokenizer; 677M params |
| Telugu evidence | none published | none published | none published |
| Desk file | (pinned) | `embeddinggemma-2-Q8_0.gguf` 309,855,456 B, sha `2188ac1deca4b77dffefd603c2776a9d76d9d74ec01841392982ebb840b09135` (ggml-org) | task-specific GGUF repos (e.g. `-retrieval-GGUF`); not enumerated |
| Phone file | none | `embeddinggemma-2-text-270m.litertlm` 164,626,432 B, sha `2d079ee2f6f066b1f368e8d7c819f55214eaef1d0513b312321901f30ab286fb`; **Snapdragon 8 Elite (SM8750) NPU build** 187,596,800 B, sha `b5615709768db4ca4fb4f04514e7e41b0680ccb12dd5f90371193f7fd12e7c99`; about 191 MB RAM on a Pixel | none |
| Caveat | — | Model card warns that **float16 produces NaN or degraded vectors**. Use Q8_0/BF16, never an F16 GGUF. | heavier; no LiteRT build |

Sources: [EmbeddingGemma 2 blog](https://blog.google/innovation-and-ai/technology/developers-tools/embeddinggemma-2), [HF search](https://huggingface.co/api/models?search=embeddinggemma-2&limit=30),
[ggml-org tree](https://huggingface.co/api/models/ggml-org/embeddinggemma-2-GGUF/tree/main), [litert tree](https://huggingface.co/api/models/litert-community/embeddinggemma-2-text-270m-litert-lm/tree/main),
[jina v5](https://jina.ai/news/jina-embeddings-v5-text-distilling-4b-quality-into-sub-1b-multilingual-embeddings). Qwen3-Embedding-0.6B also has a LiteRT build
([litert-community](https://huggingface.co/api/models?author=litert-community&search=qwen&limit=30)). Jina reports it at 64.3 MMTEB.

**Recommendation: KEEP EG1 now. SWITCH to EmbeddingGemma 2 when the phone embedder (9a phone) is built, and re-embed Desk at the same time** so both
nodes use one model and vectors stay comparable (`vec_map.model` already records the model). The gains are a phone and NPU build, an Apache license
and 8K context, not a proven Telugu improvement. Before switching, add synthetic Telugu items and queries to the `vault` (101) hybrid-retrieval eval.
Verify whether EG2 keeps EG1's `task: search result | query:` prompt format (`brain/embed/Embedder.kt`).

## 4. STT: Telugu + English + Hindi

**The best evidence found** is one table on the Shruti Telugu card: 200 clips per set, the same scorer for every model, publisher-run
([udgamlabs/shruti-telugu](https://huggingface.co/udgamlabs/shruti-telugu)). Telugu WER %:

| Model | Size | FLEURS | Kathbath | DiarBench conversational, English in Latin |
|---|---|---|---|---|
| **whisper small (what we ship)** | 264.5 MB q8 | **169.7** | 154.1 | 201.1 |
| IndicConformer Telugu int8 | 137.7 MB | **24.5** | 23.0 | 52.9 |
| SraVaani-1.0 | 908.8 MB | **22.0** | 20.3 | 47.8 |
| whisper-small Telugu fine-tune (vasista22) | 967 MB | 24.0 | 26.0 | 55.7 |
| Shruti Telugu | 29.7 MB | 38.0 | 32.9 | **45.4** |

No Telugu number was found for whisper large-v3-turbo. Code-switched Tenglish (DiarBench) is weak for every model, at 45–59 % WER.

| | **A: AI4Bharat IndicConformer (per-language, int8 ONNX)** | **B: SraVaani-1.0 (ARTPARK-IISc)** |
|---|---|---|
| What | Conformer-Large, about 120M params, hybrid CTC/RNNT; separate Telugu and Hindi models | FastConformer about 430M, hybrid TDT-CTC; 65 Indian languages including Telugu, Hindi and English |
| License | MIT (AI4Bharat). The ONNX is an OpenVoiceOS conversion, also tagged MIT. | MIT, **gated** (accept conditions with an HF login) |
| Accuracy | te FLEURS 24.5 (above); hi: AI4Bharat's 600M multilingual sibling reports 13.2 on Vaani | te FLEURS 23.1 / Kathbath 21.3; hi FLEURS 10.9 / Kathbath 9.1 (card) |
| Files | te: `model.int8.onnx` 137,677,313 B, sha `d615acecbfcffca3fa04ed8bc62284ba30cf48f90f537d4d0040b1b0e75f0b1c` + `vocab.txt` + `config.json`; hi: `model.int8.onnx` 137,677,313 B, sha `c2044177b6d44494fe40be755466845a4c7bd1b5a5d1f6a15b33b2b4ba6011cd` | about 900 MB FP16; the official ONNX is only a **Google Drive link** (no hash) |
| Runtime | ONNX Runtime (Desk Java and Android). Needs a NeMo-compatible log-mel frontend and a CTC greedy decoder in Kotlin (about 100 lines). **Risk:** the frontend must match NeMo exactly. Validate against `onnx-asr` reference outputs on synthetic clips. | Python, `trust_remote_code` / NeMo. Not usable in our JVM or Android apps until a hash-published ONNX exists. |
| Speed (est.) | 120M CTC is non-autoregressive: well under real time on the i7-14650HX, and practical on a phone (not measured) | heavier; Desk only |

Sources: [OpenVoiceOS te ONNX](https://huggingface.co/OpenVoiceOS/ai4bharat-indicconformer-te-onnx) ([tree](https://huggingface.co/api/models/OpenVoiceOS/ai4bharat-indicconformer-te-onnx/tree/main)),
[hi tree](https://huggingface.co/api/models/OpenVoiceOS/ai4bharat-indicconformer-hi-onnx/tree/main), [AI4Bharat te model](https://huggingface.co/ai4bharat/indicconformer_stt_te_hybrid_ctc_rnnt_large),
[IndicConformer-600M](https://huggingface.co/ai4bharat/indic-conformer-600m-multilingual), [SraVaani card](https://huggingface.co/ARTPARK-IISc/SraVaani-1.0), [SraVaani paper](https://arxiv.org/pdf/2608.08235).

Also considered:
- **Shruti Telugu.** It is the best on Tenglish and only 29.7 MB, but it runs on the Cactus engine, whose package **sends anonymous usage counts by default**. That breaks the "no telemetry SDKs" hard rule. Excluded; the fp32 safetensors copy is untested.
- **Qwen3-ASR-1.7B (LiteRT).** It lists 30 languages but names neither Telugu nor Hindi ([card](https://huggingface.co/litert-community/Qwen3-ASR-1.7B)).
- **Moonshine.** English-focused, and its multilingual releases do not cover Telugu or Hindi (from prior knowledge, not re-checked in this pass).
- **Gemma 4 E2B/E4B native audio.** Free once the phone LLM is installed (30 s max). Telugu quality is unknown, so it is worth one experiment, not a plan.
- **BodhanAI/AI4Bharat Indic-Transcribe.** 1.2B, 25–27 languages, code-mixed output ([card](https://huggingface.co/bodhan-ai/indic-transcribe-flex)). It is new and large, and its license was not verified.

**Recommendation:**
- **Desk.** KEEP whisper small for English. ADD IndicConformer-te and IndicConformer-hi (int8 ONNX) behind the existing `SpeechToText` interface, routed by
  language. Use a per-utterance language chip (te / en / hi, with a default in settings) and whisper's language ID only as a hint. Whisper language ID on Telugu
  with the small model is unproven.
- **Optional for Desk Hindi and Hinglish English:** `ggml-large-v3-turbo-q5_0.bin` (574,041,195 B, sha `394221709cd5ad1f40c46e6031ca61bce88931e6e088c188294c6d5a55ffa7e2`,
  MIT, [tree](https://huggingface.co/api/models/ggerganov/whisper.cpp/tree/main)). It is slower on CPU and has no Telugu evidence.
- **Phone.** Use the same two IndicConformer files on ONNX Runtime Android. For English, use whisper small or base int8, or the Gemma audio experiment.
- **SraVaani** becomes candidate B once an official, hash-published ONNX appears.

## 5. TTS: Telugu + English (+ Hindi)

| | **A: Piper Telugu voices (fast, offline, tiny)** | **B: AI4Bharat Indic Parler-TTS (quality, Desk only)** |
|---|---|---|
| Files | `te_IN-padmavathi-medium.onnx` 63,516,050 B, sha `414aa5960d91ceb6e45bbdf8c27fdc71af09f205130d7be4e99470f3c2cfa57d` (+ `.onnx.json` 4,974 B); `te_IN-google-medium.onnx` 76,829,619 B, sha `fee5f3cb88cb8658172b27e06e931da20fe4edb6b82138dbb9f3c3ccba7316d0`, multi-speaker (+ `.onnx.json`). Also `maya` and `venkatesh`. | 0.9B params, F32 safetensors |
| License | Voice data: padmavathi = IndicVoices-R **CC-BY-4.0**; google = OpenSLR 66 **CC-BY-SA-4.0**; maya = IIT-M IndicTTS (license PDF, not reviewed). All fine for personal use. | Apache-2.0, **gated** |
| Quality | **No Telugu MOS found.** Piper quality varies a lot by language. Needs an owner listening test (samples are in the repo). | Telugu Native Speaker Score 88.5–89.8 %; recommended voices Prakash and Lalitha; also Indian-English voices |
| Speed | VITS-medium, fast on CPU (Piper-class) | slow (autoregressive, PyTorch); no official ONNX (a community `phoonnx-indic-parler` export exists) |

Sources: [piper-voices te tree](https://huggingface.co/api/models/rhasspy/piper-voices/tree/main/te/te_IN?recursive=true), model cards
([padmavathi](https://huggingface.co/rhasspy/piper-voices/raw/main/te/te_IN/padmavathi/medium/MODEL_CARD), [google](https://huggingface.co/rhasspy/piper-voices/raw/main/te/te_IN/google/medium/MODEL_CARD),
[maya](https://huggingface.co/rhasspy/piper-voices/raw/main/te/te_IN/maya/medium/MODEL_CARD)), [Indic Parler-TTS](https://huggingface.co/ai4bharat/indic-parler-tts),
[open Indic TTS still trails commercial (arXiv 2604.25441)](https://arxiv.org/abs/2604.25441).

- **English.** KEEP SAPI on Desk. Optionally ADD **Kokoro-82M v1.0** (Apache-2.0; ONNX `model_q8f16.onnx` 86,033,585 B, sha `04c658aec1b6008857c2ad10f8c589d4180d0ec427e7e6118ceb487e215c3cd0`,
  [tree](https://huggingface.co/api/models/onnx-community/Kokoro-82M-v1.0-ONNX/tree/main/onnx); voice files are separate) for nicer English and Hindi voices. Kokoro has **no Telugu**.
- **Hindi.** Piper `hi_IN-pratham-medium`, which sherpa-onnx v2.0.2 now ships ([sherpa-onnx releases](https://github.com/k2-fsa/sherpa-onnx/releases)).
- **Phone.** Use the same Piper voices through sherpa-onnx (Apache-2.0, Kotlin/JNI) or ONNX Runtime. The cheapest path is the Android system `TextToSpeech` with an offline Telugu voice pack.
  Caveat: the engine is a separate app with its own network access, so the spoken text leaves our process. Use it only with an offline voice selected, and treat it as weaker on privacy.

**Recommendation: ADD Piper te_IN-padmavathi (and google) through the existing `PiperTts` adapter now.** Pin the files; the adapter already refuses unpinned ones.
Use Indic Parler-TTS only if the owner's listening test rejects Piper.

## 6. VAD and wake word

- **VAD.** KEEP Silero in whisper.cpp. A cheap optional bump is `ggml-silero-v6.2.0.bin`: the same 885,098 B size, sha `2aa269b785eeb53a82983a20501ddf7c1d9c48e33ab63a41391ac6c9f7fb6987`
  ([ggml-org/whisper-vad](https://huggingface.co/api/models/ggml-org/whisper-vad/tree/main)). It is a one-line pin change, but test it on the selftest WAVs first. On the phone, use Silero through sherpa-onnx.
- **Wake word: do not build now.** The power-button assistant, QS tile and widget cover the entry points (ARCHITECTURE §16 already makes wake word optional and charging-only).
  If it is wanted later, openWakeWord code is Apache-2.0, but its pre-trained models are non-commercial, and a custom "hey vault" phrase needs a Python training notebook
  ([Android port](https://github.com/Re-MENTIA/openwakeword-android-kt)). sherpa-onnx keyword spotting has no Telugu model. The battery cost and false accepts are not worth it yet.

## 7. Guardrails and agent techniques worth adopting cheaply

1. **Grammar-constrained decoding: already adopted.** `PlanGrammar.plannerGbnf()` is sent as llama-server's `grammar` on every planner call (`LlmPlanner.kt:397`), and the Reader uses `objectGbnf`. This **eliminates syntax-invalid plans**: bad JSON, unknown tools, wrong arg order, bad enums, more than 12 steps.
   It does **not** stop semantic errors: the wrong tool, a `$sN` reference to a later step, invented dates, or a reply in the wrong language. The remaining invalid-plan rate therefore comes from those.
   Cheap upgrade: make the grammar **positional**, so step k's reference rule only allows `s1…s(k-1)`. The current `stepid ::= "s" [1-9] [0-9]?` allows forward and self references. That is about 20 lines in `PlanGrammar.kt` and removes a whole class of `StaticPlanChecker` rejections.
2. **Keep thinking off under grammar.** The grammar applies from the first generated token, so a model that wants to emit `<think>` first fights it. Pre-filling the empty think block, as today, is correct. Any new model (Gemma 4) needs the equivalent in its template.
3. **Script and language compliance guard** for companion replies: a deterministic check that the reply's script matches the request (Telugu, Devanagari or Latin). On failure, retry once, then show a fixed reply. The motivation is the "collapse to English" and "script spillage" failures in arXiv 2611.09085.
4. **The architecture is already the CaMeL pattern** (privileged planner plus quarantined reader with capability tags; [arXiv 2503.18813](https://arxiv.org/abs/2503.18813)). Nothing new in 2026 replaces it. Do not add an LLM-as-judge guard in the action path.
5. **Cheap speed and heat wins** (the owner reports overheating). In `LlamaServerManager.command()`:
   - **idle-unload** llama-server after N minutes with no requests;
   - cap `-t` threads;
   - add `-ctk q8_0 -ctv q8_0` (KV quantization);
   - keep one `-np 1`;
   - for Gemma 4, optionally use the MTP draft head. Check that grammar and speculative decoding work together in this build first.

   whisper-cli at 8–16 threads while the GPU is busy is the other heat source. Limit it to about 6.

## 8. Integration notes (files that would change)

| Change | Files |
|---|---|
| Qwen3.5-9B candidate (via 9c pipeline) | `shared/src/desktopMain/resources/brain/models.json` (new entry), `brain/desk/LlamaCppExecutor.kt` (verify that `Qwen3ChatMl` matches the Qwen3.5 template, else add `Qwen35ChatMl`), Desk settings for model path, `brain/selfupdate/GoldenCases.kt` + `EvalSuites.kt` (add about 40 synthetic Telugu, Tenglish and Hinglish cases) |
| Gemma 4 12B A/B | same, plus a new `PromptTemplate` in `LlamaCppExecutor.kt`; `-ngl` / embedder-on-CPU handling in `LlamaServerManager.kt` / `LlamaCppEmbedder.kt` |
| Positional plan grammar, reply-script guard | `shared/src/commonMain/.../brain/PlanGrammar.kt`, `LlmPlanner.kt`, `LlmPlannerTest.kt` |
| Heat/idle | `brain/desk/LlamaServerManager.kt` (idle stop, `-t`, `-ctk/-ctv`), `voice/desk/WhisperCppStt.kt` (thread cap) |
| EmbeddingGemma 2 | `models.json`, `brain/desk/LlamaCppEmbedder.kt`, `brain/embed/Embedder.kt` (prompt format), a re-embed Night job keyed on `vec_map.model`; Android embedder (new, `androidCore`) |
| IndicConformer STT | new `voice/desk/IndicConformerStt.kt` (desktopMain) + a shared CTC decoder and log-mel frontend in commonMain (pure Kotlin); `voice/VoiceContracts.kt` (language-routed `SpeechToText`), `resources/voice/voice-models.json`, `desk/VoiceUi.kt` (language chip); **new dependency** `com.microsoft.onnxruntime:onnxruntime` (Desk) / `onnxruntime-android` (phone) pinned in `gradle/verification-metadata.xml` |
| Piper Telugu voices | `resources/voice/voice-models.json` (replace `UNPINNED` entries), `voice/desk/PiperTts.kt` (per-language voice choice; sample rate from `.onnx.json`), `voice/desk/VoiceSettings.kt` |
| Telugu deterministic layer (no model needed, highest value per hour) | `capture/DateParser.kt` (`repu`, `ellundi`, `ivala`, `ninna`, `saayantram`, `udayam`, `raatri`, `… ki` / `… gantalaki`, Telugu script equivalents), `voice/VoiceRouter.kt` (Telugu capture prefixes such as `gurthu cheyyi`, `note cheyyi`, and question words such as `enti`, `eppudu`, `ela`, `cheppu`), `brain/reflex/ReflexSeedData.kt`, `VoiceRouterTest` golden set |
| Phone LLM | `androidCore` `LiteRtLmExecutor` (new), an Android `models.json` (pinned `.litertlm`), StaticPlanChecker retry on the phone (no GBNF there yet) |
| Silero v6.2.0 (optional) | `resources/voice/voice-models.json` |

## 9. Owner approval list (exact downloads; none performed)

Priority order. URL form: `https://huggingface.co/<repo>/resolve/main/<file>`. Sizes are bytes from the HF API. sha256 values are the HF LFS ids shown above.

| # | File | URL | Size | License | Why |
|---|---|---|---|---|---|
| 1 | Qwen3.5-9B-Q4_K_M.gguf | https://huggingface.co/unsloth/Qwen3.5-9B-GGUF/resolve/main/Qwen3.5-9B-Q4_K_M.gguf | 5.68 GB | Apache-2.0 | Desk planner candidate |
| 2 | IndicConformer te `model.int8.onnx` + `vocab.txt` + `config.json` | https://huggingface.co/OpenVoiceOS/ai4bharat-indicconformer-te-onnx/resolve/main/model.int8.onnx (and the same path for the two small files) | 137.7 MB | MIT | Telugu STT (Desk + phone) |
| 3 | IndicConformer hi `model.int8.onnx` + `vocab.txt` + `config.json` | https://huggingface.co/OpenVoiceOS/ai4bharat-indicconformer-hi-onnx/resolve/main/model.int8.onnx | 137.7 MB | upstream MIT (mirror shows no tag) | Hindi STT |
| 4 | te_IN-padmavathi-medium.onnx + .onnx.json | https://huggingface.co/rhasspy/piper-voices/resolve/main/te/te_IN/padmavathi/medium/te_IN-padmavathi-medium.onnx | 63.5 MB | MIT code / CC-BY-4.0 data | Telugu TTS |
| 5 | te_IN-google-medium.onnx + .onnx.json | https://huggingface.co/rhasspy/piper-voices/resolve/main/te/te_IN/google/medium/te_IN-google-medium.onnx | 76.8 MB | MIT code / CC-BY-SA-4.0 data | Telugu TTS (multi-speaker) |
| 6 | Piper Windows binary | rhasspy/piper GitHub release (**size and sha not retrieved in this research**; hash at download and pin) | ~20 MB (unverified) | MIT | runs #4/#5 via `PiperTts` |
| 7 | gemma-4-12B-it-qat-UD-Q4_K_XL.gguf | https://huggingface.co/unsloth/gemma-4-12B-it-qat-GGUF/resolve/main/gemma-4-12B-it-qat-UD-Q4_K_XL.gguf | 6.72 GB | Apache-2.0 | Telugu A/B only |
| 8 | gemma-4-E2B-it.litertlm (and/or `-gpu`) | https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/main/gemma-4-E2B-it.litertlm | 2.48 GB (2.39 GB GPU) | Apache-2.0 | Phone LLM |
| 9 | gemma-4-E4B-it.litertlm | https://huggingface.co/litert-community/gemma-4-E4B-it-litert-lm/resolve/main/gemma-4-E4B-it.litertlm | 3.49 GB | Apache-2.0 | Phone quality LLM |
| 10 | embeddinggemma-2-Q8_0.gguf | https://huggingface.co/ggml-org/embeddinggemma-2-GGUF/resolve/main/embeddinggemma-2-Q8_0.gguf | 309.9 MB | Apache-2.0 | Desk embedder (with phone) |
| 11 | embeddinggemma-2-text-270m_Qualcomm_SM8750.litertlm (fallback: generic 164.6 MB file) | https://huggingface.co/litert-community/embeddinggemma-2-text-270m-litert-lm/resolve/main/embeddinggemma-2-text-270m_Qualcomm_SM8750.litertlm | 187.6 MB | Apache-2.0 | Phone embedder |
| 12 | ggml-silero-v6.2.0.bin (optional) | https://huggingface.co/ggml-org/whisper-vad/resolve/main/ggml-silero-v6.2.0.bin | 0.9 MB | MIT | VAD bump |
| 13 | ggml-large-v3-turbo-q5_0.bin (optional) | https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-large-v3-turbo-q5_0.bin | 574 MB | MIT | better Hindi/English on Desk |
| 14 | Kokoro `model_q8f16.onnx` + voices (optional) | https://huggingface.co/onnx-community/Kokoro-82M-v1.0-ONNX/resolve/main/onnx/model_q8f16.onnx | 86 MB + voices | Apache-2.0 | nicer English/Hindi TTS |

New code dependencies, which need a pinned version plus `verification-metadata.xml`: `com.microsoft.onnxruntime:onnxruntime` (Desk) and `onnxruntime-android`.
Versions were not checked here; pick the latest stable when implementing. Also the LiteRT-LM Android artifact; its Maven coordinate was not confirmed here
([Kotlin guide](https://ai.google.dev/edge/litert-lm/android)). The llama.cpp b13368 build is recent (latest is b13712, 25 Dec 2026,
[releases](https://github.com/ggml-org/llama.cpp/releases)), so Qwen3.5 and Gemma 4 support should already be present. Confirm with a load test.

## 10. Where evidence is thin (honest list)

- No published Telugu or Tenglish benchmark for Qwen3.5-9B, Gemma 4 12B/E2B/E4B or Qwen3-8B at these sizes. The Desk and phone LLM picks rest on tool-use numbers, family-level Indic results and our own future eval.
- No Telugu MOS for Piper te_IN voices. Indic Parler's scores are self-reported.
- The STT comparison table comes from one competitor's model card (Shruti), though the protocol is consistent. SraVaani numbers are self-reported.
- Every speed number for this laptop is an estimate. LiteRT numbers are from a newer phone than the OnePlus 13.
- EmbeddingGemma 2's claim that it matches EG1 on multilingual comes from Google. No Telugu retrieval data exists for any candidate.
- Silero v6 quality gains are not verified here.
