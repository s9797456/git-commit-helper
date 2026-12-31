package com.caye.commithelper.llm

import com.google.gson.JsonElement
import com.google.gson.JsonParser

/** Parses the OpenAI-compatible GET /models answer used by Ollama and LM Studio. */
object ModelDiscovery {

    /** Accepts both {"data":[{"id":...}]} (OpenAI-compatible) and Ollama's {"models":[...]}. */
    fun parseModelIds(body: String): List<String> {
        val root = JsonParser.parseString(body)
        if (!root.isJsonObject) return emptyList()
        val obj = root.asJsonObject
        val array = (obj.get("data") ?: obj.get("models"))?.takeIf { it.isJsonArray }?.asJsonArray
            ?: return emptyList()
        val ids = LinkedHashSet<String>()
        for (element in array) {
            if (!element.isJsonObject) continue
            val item = element.asJsonObject
            val candidate = firstString(item.get("id"), item.get("name"), item.get("model"))
            if (!candidate.isNullOrBlank()) ids.add(candidate)
        }
        return ids.toList()
    }

    private fun firstString(vararg elements: JsonElement?): String? {
        for (element in elements) {
            if (element != null && element.isJsonPrimitive) return element.asString
        }
        return null
    }
}
