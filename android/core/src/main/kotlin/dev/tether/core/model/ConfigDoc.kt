package dev.tether.core.model

import kotlinx.serialization.json.*

/**
 * 설정 문서 편집 함수. 앱이 모르는 필드를 잃지 않도록 원본 [JsonObject] 를 그대로 다룬다.
 */
object ConfigDoc {
    fun backends(doc: JsonObject): List<JsonObject> = doc.objects("backends")
    fun catalog(doc: JsonObject): List<JsonObject> = doc.objects("catalog").sortedBy { it.int("order") ?: 0 }
    fun backend(doc: JsonObject, id: String) = backends(doc).firstOrNull { it.str("id") == id }
    fun entry(doc: JsonObject, id: String) = catalog(doc).firstOrNull { it.str("id") == id }
    fun efforts(entry: JsonObject): List<JsonObject> = entry.objects("efforts")

    /** id 가 [originalId] 인 항목을 교체하고, 없으면 추가한다. id 를 바꾸면 참조도 따라간다. */
    fun putBackend(doc: JsonObject, originalId: String?, value: JsonObject): JsonObject {
        val newId = value.str("id")
        var out = doc.with("backends", put(doc.objects("backends"), originalId, value))
        if (originalId != null && newId != null && originalId != newId) {
            out = out.with("catalog", JsonArray(out.objects("catalog").map {
                if (it.str("backend_id") == originalId) it.with("backend_id", JsonPrimitive(newId)) else it
            }))
        }
        return out
    }

    fun removeBackend(doc: JsonObject, id: String) =
        doc.with("backends", JsonArray(doc.objects("backends").filterNot { it.str("id") == id }))

    fun putEntry(doc: JsonObject, originalId: String?, value: JsonObject): JsonObject {
        var out = doc.with("catalog", put(doc.objects("catalog"), originalId, value))
        val def = doc.str("default_catalog_id")
        if (def == null || (originalId != null && def == originalId)) out = out.with("default_catalog_id", value["id"] ?: JsonNull)
        return out
    }

    fun removeEntry(doc: JsonObject, id: String): JsonObject {
        val rest = doc.objects("catalog").filterNot { it.str("id") == id }
        var out = doc.with("catalog", JsonArray(rest))
        if (doc.str("default_catalog_id") == id) out = out.with("default_catalog_id", rest.firstOrNull()?.get("id") ?: JsonNull)
        return out
    }

    fun setDefault(doc: JsonObject, id: String) = doc.with("default_catalog_id", JsonPrimitive(id))

    /** 표시 순서를 [ids] 순서대로 다시 매긴다. */
    fun reorder(doc: JsonObject, ids: List<String>): JsonObject = doc.with("catalog", JsonArray(doc.objects("catalog").map {
        val i = ids.indexOf(it.str("id"))
        if (i >= 0) it.with("order", JsonPrimitive(i)) else it
    }))

    fun uniqueId(base: String, taken: Collection<String>): String {
        val clean = base.lowercase().replace(Regex("[^a-z0-9._-]+"), "-").trim('-', '.', '_').ifEmpty { "item" }.take(48)
        if (clean !in taken) return clean
        var n = 2
        while ("$clean-$n" in taken) n++
        return "$clean-$n"
    }

    fun newEntry(id: String, name: String, backendId: String, model: String, order: Int): JsonObject = buildJsonObject {
        put("id", id); put("name", name); put("description", ""); put("backend_id", backendId); put("model", model)
        put("order", order); put("hidden", false)
        putJsonObject("capabilities") { put("tools", true); put("images", false); put("reasoning", false) }
        put("default_effort", "default")
        putJsonArray("efforts") { add(newEffort("default", "기본")) }
        putJsonObject("sampling") { put("temperature", JsonNull); put("top_p", JsonNull) }
        put("instructions", "")
    }

    fun newEffort(id: String, label: String): JsonObject = buildJsonObject {
        put("id", id); put("label", label); put("context_limit", 32768); put("max_output_tokens", 8192); put("compact_at", 24576)
        putJsonObject("params") {}
    }

    private fun put(list: List<JsonObject>, originalId: String?, value: JsonObject): JsonArray {
        val i = if (originalId == null) -1 else list.indexOfFirst { it.str("id") == originalId }
        return JsonArray(if (i < 0) list + value else list.toMutableList().also { it[i] = value })
    }
}

fun JsonObject.with(key: String, value: JsonElement): JsonObject = JsonObject(LinkedHashMap(this).also { it[key] = value })
fun JsonObject.without(key: String): JsonObject = JsonObject(LinkedHashMap(this).also { it.remove(key) })
fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull
fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull
fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull
fun JsonObject.obj(key: String): JsonObject = this[key] as? JsonObject ?: JsonObject(emptyMap())
fun JsonObject.objects(key: String): List<JsonObject> = (this[key] as? JsonArray)?.filterIsInstance<JsonObject>() ?: emptyList()
