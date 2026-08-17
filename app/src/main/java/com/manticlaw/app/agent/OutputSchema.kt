package com.manticlaw.app.agent

import kotlinx.serialization.Serializable

/**
 * Describes the structured JSON output schema the agent should produce
 * after completing its task. Inspired by MobileRun's StructuredOutputAgent.
 *
 * Usage: attach to AgentLoop.start() to instruct the agent to output
 * a JSON object with the specified fields after task completion.
 *
 * Example schema for battery query:
 *   OutputSchema(fields = listOf(
 *       SchemaField("battery", FieldType.NUMBER, "Battery percentage 0-100"),
 *       SchemaField("charging", FieldType.BOOLEAN, "Whether device is charging")
 *   ))
 */
@Serializable
data class OutputSchema(
    val fields: List<SchemaField>,
    val strict: Boolean = true,
) {
    @Serializable
    data class SchemaField(
        val name: String,
        val type: FieldType,
        val description: String,
        val required: Boolean = true,
        val enumValues: List<String> = emptyList(),
    )

    @Serializable
    enum class FieldType { STRING, NUMBER, BOOLEAN, LIST, OBJECT }

    /**
     * Produces a JSON Schema string to embed in the agent system prompt.
     * Instructs the LLM on the exact output format expected.
     */
    fun toSystemPromptAppendix(): String {
        val fieldList = fields.joinToString("\n") { f ->
            val typeStr = when (f.type) {
                FieldType.STRING -> if (f.enumValues.isNotEmpty()) "string — one of: ${f.enumValues}" else "string"
                FieldType.NUMBER -> "number"
                FieldType.BOOLEAN -> "boolean"
                FieldType.LIST -> "array"
                FieldType.OBJECT -> "object"
            }
            val req = if (f.required) "[required]" else "[optional]"
            "  - ${f.name} ($typeStr) $req: ${f.description}"
        }
        return """

=== STRUCTURED OUTPUT REQUIRED ===
After completing your task, you MUST output a JSON object with exactly these fields:
$fieldList

Output the JSON object on a NEW LINE, enclosed in triple backticks:
```json
{...your output...}
```

${if (strict) "Include ONLY the fields listed above. Do not add extra fields." else "You may include additional fields."}
==================================
        """.trimIndent()
    }

    /**
     * Extracts structured JSON output from the final agent response.
     * Looks for a ```json ... ``` block or a bare JSON object.
     */
    fun extractFromResponse(response: String): String? {
        // 1. Try ```json ... ``` block
        val jsonBlockRegex = Regex("""```json\s*(\{[\s\S]*?\})\s*```""", RegexOption.IGNORE_CASE)
        jsonBlockRegex.find(response)?.let { return it.groupValues[1].trim() }
        // 2. Try bare JSON object at end of response
        val lastBrace = response.lastIndexOf('{')
        if (lastBrace >= 0) {
            val candidate = response.substring(lastBrace).trim()
            if (candidate.endsWith('}')) return candidate
        }
        return null
    }
}
