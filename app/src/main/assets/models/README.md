# LiteRT Models

Drop `.tflite` model flatbuffers here for on-device inference via LiteRT.

## Naming convention

```
models/
├── gemma-2b.tflite          # Gemma 2B (Q4 quantized, ~1.4GB)
├── gemma-2b-it.tflite       # instruction-tuned variant
├── tinyllama-1.1b.tflite    # TinyLlama 1.1B (Q4, ~700MB)
└── phi-2-mini.tflite        # Phi-2 mini
```

## Model spec format

In Settings → Model, set the model spec to:

```
local-<family>:<path>
```

Where:
- `<family>` = tokenizer family (`gemma`, `tinyllama`, `phi`)
- `<path>`   = relative path under `assets/` (e.g. `models/gemma-2b.tflite`)

Example: `local-gemma:models/gemma-2b.tflite`

## Tokenizers

Tokenizer files (HuggingFace `tokenizer.json` format) go in
`assets/tokenizers/<family>/tokenizer.json`. The `LocalLlmClient` loads
them at app startup based on the model family prefix.

## Where to get models

- Gemma: https://ai.google.dev/gemma/docs/tf_lite (conversion instructions)
- TinyLlama: https://huggingface.co/TinyLlama/TinyLlama-1.1B-Chat-v1.0 (use `convert_to_tflite.py`)
- AI Edge Torch: https://github.com/google-ai-edge/ai-edge-torch (PyTorch → LiteRT)

## Notes

- Models are extracted from the APK to `filesDir/litert_models/` on first load
  (LiteRT requires a seekable File; AssetManager fds break mmap on some devices).
- NNAPI delegate is used by default (Android 8.1+); GPU delegate is opt-in
  via `RuntimeOptions.useGpu` but disabled by default because some int8
  quantized models fail GPU compilation.
- Inference is serialized per-model via a Mutex — LiteRT interpreters are
  not thread-safe.

## Embedding models (semantic RAG)

The memory search engines ([`SemanticSearchEngine`] /
[`VectorSearchIndex`]) use REAL on-device embeddings via
[`EmbeddingEngine`] whenever a sentence-embedding model is present here.
Without one, they transparently fall back to a TF-IDF hash-projection
approximation, so the app works either way.

Drop a `.tflite` sentence-embedding model at:

```
models/all-minilm-l6-v2.tflite
```

Two input signatures are auto-detected (by probing input tensors):

1. **Single STRING input** — e.g. Universal Sentence Encoder Lite
   (`[1] string → [1, N] float`). No tokenizer needed.
2. **2-3 INT inputs** — e.g. MiniLM (`input_ids`, `attention_mask`,
   `token_type_ids`, int32 `[1, seqLen] → [1, N] float`). Requires a
   WordPiece-style tokenizer registered at runtime via
   `EmbeddingEngine.registerTokenizer("models/all-minilm-l6-v2.tflite", encode)`
   (the vocab lives next to the model file).

Suggested source: INT8-quantized `all-MiniLM-L6-v2` tflite (≈23 MB,
384-d output) from Hugging Face sentence-transformers conversions.
