package com.manticlaw.app.data.local

import android.util.Log
import com.manticlaw.app.data.llm.LlmClient
import com.manticlaw.app.data.model.LlmUsage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * On-device chat completion via LiteRT.
 *
 * Exposes the same [LlmClient.complete] signature so [UnifiedLlmClient] can
 * route "local-*" models to it transparently.
 *
 * This implementation is intentionally model-agnostic at the wire level: it
 * assumes a SentencePiece / Tiktoken-style tokenizer has already been
 * registered via [registerTokenizer] for the model family in use. The agent
 * loop only needs text in / text out — tokenization is an internal concern.
 *
 * For real production use you'd typically ship:
 *   - A Gemma 2B / TinyLlama 1.1B .tflite (Q4-quantized, ~1.5GB)
 *   - A tokenizer.json (HuggingFace fast-tokenizer format)
 *   - A chat template (defaulting to "<start_of_turn>user\n{msg}<end_of_turn>")
 *
 * This class provides the runtime scaffolding; the tokenizer is injected so
 * users can plug in any model family without recompiling.
 */
@Singleton
open class LocalLlmClient @Inject constructor(
    private val engine: LiteRtEngine,
) {

    /** Pluggable tokenizer — registered per model family at app startup. */
    interface Tokenizer {
        /** Encode a string to a token-id array (no special tokens added). */
        fun encode(text: String): IntArray

        /** Decode token ids back to text. */
        fun decode(tokens: IntArray): String

        /** Chat-template prefix to inject before user/assistant messages. */
        fun chatTemplate(messages: List<LlmClient.Message>): String

        /** EOS / pad token ids — used to size the output buffer and stop generation. */
        val eosTokenId: Int
        val padTokenId: Int
        val maxContextLength: Int
    }

    /**
     * Registered tokenizers, keyed by model family prefix (e.g. "gemma", "tinyllama").
     *
     * ConcurrentHashMap because [registerTokenizer] is called from
     * [com.manticlaw.app.ManticlawApplication.onCreate] (main thread) while
     * [complete] reads from Dispatchers.IO. A plain mutableMapOf races and can
     * corrupt the map's internal state under concurrent access.
     */
    private val tokenizers = ConcurrentHashMap<String, Tokenizer>()

    fun registerTokenizer(family: String, tokenizer: Tokenizer) {
        tokenizers[family.lowercase()] = tokenizer
    }

    /**
     * Run a chat completion on-device.
     *
     * @param modelPath Same path format as [LiteRtEngine.runIntSingle].
     * @param family    Tokenizer family (e.g. "gemma"). Must be registered
     *                  via [registerTokenizer] first.
     *
     * D-L5: `temperature` was previously accepted but silently ignored (the
     * greedy-decode loop below never consults it). The parameter has been
     * removed from the signature so callers don't expect sampling behavior
     * the implementation doesn't provide. Sampling support will be added
     * alongside top-p / top-k in a future iteration.
     */
    open suspend fun complete(
        modelPath: String,
        family: String,
        messages: List<LlmClient.Message>,
        maxTokens: Int = 512,
    ): LlmClient.CompletionResult = decode(modelPath, family, messages, maxTokens) { }

    /**
     * Streaming variant of [complete]: emits one [LlmClient.StreamChunk.TextDelta]
     * per decoded token plus a trailing [LlmClient.StreamChunk.Done], so the
     * agent loop can show live text in offline mode instead of a blank screen
     * for the whole generation.
     */
    fun stream(
        modelPath: String,
        family: String,
        messages: List<LlmClient.Message>,
        maxTokens: Int = 512,
    ): kotlinx.coroutines.flow.Flow<LlmClient.StreamChunk> = kotlinx.coroutines.flow.flow {
        val result = decode(modelPath, family, messages, maxTokens) { token ->
            emit(LlmClient.StreamChunk.TextDelta(token))
        }
        emit(LlmClient.StreamChunk.Done(result.finishReason.ifBlank { null }))
    }

    /**
     * Shared greedy-decode core for [complete] and [stream]. [onToken] is
     * invoked once per decoded token; [complete] passes a no-op, [stream]
     * forwards the token to the flow collector.
     */
    private suspend fun decode(
        modelPath: String,
        family: String,
        messages: List<LlmClient.Message>,
        maxTokens: Int,
        onToken: suspend (String) -> Unit,
    ): LlmClient.CompletionResult = withContext(Dispatchers.IO) {
        val eng = engine ?: throw LiteRtException("LiteRT engine is null")
        if (!eng.isAvailable) {
            throw LiteRtException("LiteRT not available on this device — install a build matching the device ABI")
        }
        val tokenizer = tokenizers[family.lowercase()]
            ?: throw LiteRtException("No tokenizer registered for family '$family'. Call registerTokenizer() at app startup.")

        // ---- KV-cache limitation ----
        // This implementation re-runs the model on the full prompt + generated
        // tokens at each decode step (O(n²) compute). Real on-device LLM
        // inference uses a KV cache to avoid recomputing prompt embeddings.
        // LiteRT's Task Library doesn't yet expose KV-cache APIs for causal
        // LLMs, so we cap maxTokens to 64 to keep per-step latency tolerable
        // (~1-2s/step on a Snapdragon 8 Gen 2 with Gemma 2B Q4).
        //
        // For agent-loop use this is acceptable: the system prompt asks for
        // concise THOUGHT + ACTION lines, which fit in 64 tokens. Longer
        // responses will be cut off — the agent will see the truncation and
        // retry on the next step with a fresh prompt.
        val effectiveMaxTokens = minOf(maxTokens, 64)

        val prompt = tokenizer.chatTemplate(messages)
        val promptTokens = tokenizer.encode(prompt)
        val promptTokenCount = promptTokens.size.toLong()
        val ctxLen = tokenizer.maxContextLength
        val availableCtx = (ctxLen - effectiveMaxTokens).coerceAtLeast(16)
        val truncated = if (promptTokens.size > availableCtx) {
            Log.w(TAG, "Prompt ${promptTokens.size} tokens exceeds context window $ctxLen — truncating left")
            val systemMsg = messages.firstOrNull { it.role == "system" }
            val systemTokens = systemMsg?.let { tokenizer.encode(tokenizer.chatTemplate(listOf(it))) } ?: IntArray(0)
            val nonSystemMsgs = messages.filter { it.role != "system" }
            val nonSystemTokens = tokenizer.encode(tokenizer.chatTemplate(nonSystemMsgs))
            if (systemTokens.isNotEmpty() && systemTokens.size < availableCtx) {
                val remainingSlots = availableCtx - systemTokens.size
                val startIdx = (nonSystemTokens.size - remainingSlots).coerceIn(0, nonSystemTokens.size)
                val recentNonSystem = nonSystemTokens.copyOfRange(startIdx, nonSystemTokens.size)
                systemTokens + recentNonSystem
            } else {
                val startIdx = (promptTokens.size - availableCtx).coerceIn(0, promptTokens.size)
                promptTokens.copyOfRange(startIdx, promptTokens.size)
            }
        } else {
            promptTokens
        }

        // Ensure truncation didn't split template mid-turn — re-encode with prompt suffix if needed
        val truncatedText = tokenizer.decode(truncated)
        val finalTruncated = if (!truncatedText.endsWith("<start_of_turn>model\n") && !truncatedText.endsWith("<start_of_turn>model")) {
            val suffixTokens = tokenizer.encode("<start_of_turn>model\n")
            truncated + suffixTokens
        } else {
            truncated
        }

        // Greedy decode (deterministic) for stability during agent execution.
        // Real sampling would consult a `temperature` parameter here with
        // top-p / top-k — see the D-L5 note on [complete].
        val generated = StringBuilder()
        val inputTokens = finalTruncated.toMutableList()
        val eos = tokenizer.eosTokenId
        var stepsGenerated = 0
        var stopReason = "length" // default — overridden if EOS is hit
        // Query the model's output shape to determine the vocab size (last dim).
        // For a causal LM with input [1, seq_len], output is [1, seq_len, vocab]
        // or [1, vocab]. We take the last dimension as the vocab size.
        val outputShape = runCatching { eng.outputShape(modelPath) }.getOrNull()
        val vocabSize = outputShape?.lastOrNull()?.coerceAtLeast(1)
            ?: throw LiteRtException("Cannot determine vocab size for '$modelPath' — output shape query failed")
        // D-C4: most Q4-quantized TFLite causal-LM models (Gemma 2B, TinyLlama
        // 1.1B, etc.) emit only the LAST-TOKEN logits [1, vocab] per decode step,
        // not the full [1, seq, vocab] sequence. Allocating `seqLen * vocabSize`
        // floats per step on a 256k-vocab model with seqLen=128 would consume
        // ~128 MiB per step and OOM within a handful of steps. Probe the output
        // shape once and pick the smallest allocation that satisfies the model.
        //
        //   2-D output [1, vocab]     → single-token output, alloc = vocabSize
        //   3-D output [1, seq, vocab]→ full-sequence output, alloc = seqLen*vocab
        //                                 (we only argmax the last slice)
        val isSingleTokenOutput = outputShape != null && outputShape.size == 2
        try {
            for (ignored in 0 until effectiveMaxTokens) {
                // Pad/truncate input to the model's expected seq length.
                val seqLen = minOf(inputTokens.size, ctxLen)
                val inputSlice = if (inputTokens.size > ctxLen) {
                    inputTokens.subList(inputTokens.size - ctxLen, inputTokens.size).toIntArray()
                } else {
                    inputTokens.toIntArray()
                }
                // ---- Token IDs are int32, NOT float ----
                // TFLite causal-LM models declare their input tensor as int32
                // (token IDs). Passing a FloatArray throws
                // IllegalArgumentException at interpreter.run(). Use
                // runIntSingle which passes the IntArray directly.
                // We only use seqLen elements (the rest of inputSlice is
                // already exactly seqLen long).
                val inputForInference = if (inputSlice.size == seqLen) inputSlice else inputSlice.copyOf(seqLen)
                val outputSize = if (isSingleTokenOutput) vocabSize else seqLen * vocabSize
                val logits = try {
                    eng.runIntSingle(modelPath, inputForInference, outputSize = outputSize)
                } catch (e: Throwable) {
                    // D-C4 fallback: if the model actually wanted the full-sequence
                    // output buffer but we probed a single-token shape (or vice
                    // versa), retry once with the larger allocation before
                    // surfacing the error. This guards against models whose
                    // output tensor has a dynamic seq dim that reported as 2-D
                    // at probe time.
                    if (isSingleTokenOutput) {
                        Log.w(
                            TAG,
                            "Single-token output probe failed at step $stepsGenerated; retrying with full-seq allocation: ${e.message}"
                        )
                        eng.runIntSingle(modelPath, inputForInference, outputSize = seqLen * vocabSize)
                    } else {
                        throw e
                    }
                }
                // The model returns logits for the next position; argmax for greedy.
                // For [1, vocab] outputs the slice is the whole array.
                // For [1, seq, vocab] outputs we want the logits for the LAST token.
                val lastSlice = if (logits.size <= vocabSize) {
                    logits
                } else {
                    val from = ((seqLen - 1) * vocabSize).coerceIn(0, (logits.size - vocabSize).coerceAtLeast(0))
                    val to = (from + vocabSize).coerceAtMost(logits.size)
                    logits.copyOfRange(from, to)
                }
                val nextToken = argmax(lastSlice)
                if (nextToken == eos || nextToken < 0) {
                    stopReason = "stop"
                    break
                }
                val tokenText = tokenizer.decode(intArrayOf(nextToken))
                generated.append(tokenText)
                inputTokens.add(nextToken)
                stepsGenerated++
                // Emit every token (previously batched at 32 with a Log.d) so
                // the UI streams live; the flow collector handles throttling.
                onToken(tokenText)
            }
        } catch (e: LiteRtException) {
            Log.e(TAG, "LiteRT inference failed at step $stepsGenerated", e)
            throw e
        }
        finalize(generated.toString(), promptTokenCount, stepsGenerated, stopReason)
    }

    private fun finalize(
        text: String,
        promptTokenCount: Long,
        tokensGenerated: Int,
        finish: String = "stop",
    ): LlmClient.CompletionResult {
        // Report the real prompt token count so the agent loop's token-budget
        // guard (maxSessionTokens) actually works. Previously promptTokens was
        // reported as 0, so the budget only counted completion tokens and
        // never tripped even on huge prompts.
        val completion = tokensGenerated.toLong()
        val usage = LlmUsage(
            promptTokens = promptTokenCount,
            completionTokens = completion,
            totalTokens = promptTokenCount + completion,
        )
        return LlmClient.CompletionResult(text, usage, finish)
    }

    private fun argmax(arr: FloatArray): Int {
        var bestIdx = 0
        var bestVal = Float.NEGATIVE_INFINITY
        var hasValid = false
        for (i in arr.indices) {
            val v = arr[i]
            if (!v.isNaN() && v > bestVal) {
                bestVal = v
                bestIdx = i
                hasValid = true
            }
        }
        return if (hasValid) bestIdx else -1
    }

    companion object {
        private const val TAG = "LocalLlmClient"
    }
}
