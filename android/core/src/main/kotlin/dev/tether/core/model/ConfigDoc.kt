package dev.tether.core.model

import kotlinx.serialization.json.*

/**
 * 설정 문서 편집 함수. 앱이 모르는 필드를 잃지 않도록 원본 [JsonObject] 를 그대로 다룬다.
 */
object ConfigDoc {
    fun models(doc: JsonObject): List<JsonObject> = doc.objects("models")
    fun profiles(doc: JsonObject): List<JsonObject> = doc.objects("profiles").sortedBy { it.int("order") ?: 0 }
    fun profilesOf(doc: JsonObject, modelId: String) = profiles(doc).filter { it.str("model_id") == modelId }
    fun model(doc: JsonObject, id: String?) = models(doc).firstOrNull { it.str("id") == id }
    fun profile(doc: JsonObject, id: String?) = profiles(doc).firstOrNull { it.str("id") == id }
    fun modelOf(doc: JsonObject, profile: JsonObject) = model(doc, profile.str("model_id"))

    /** 이 프로파일에서 고를 수 있는 thinking. 순서는 모델이 정한 대로다. */
    fun thinking(doc: JsonObject, profile: JsonObject): List<JsonObject> {
        val allowed = profile.strings("thinking")
        return modelOf(doc, profile)?.objects("thinking").orEmpty().filter { it.str("id") in allowed }
    }

    /** 프로파일에서 바꾼 값이 모델의 값보다 우선한다. */
    fun settings(doc: JsonObject, profile: JsonObject): JsonObject =
        JsonObject(modelOf(doc, profile)?.obj("settings").orEmpty() + profile.obj("settings"))

    fun putProfile(doc: JsonObject, value: JsonObject): JsonObject = doc.with("profiles", put(doc.objects("profiles"), value))

    /** 같은 모델의 다른 프로파일을 본떠 만든다. 별명은 겹치지 않게 번호를 붙인다. */
    fun copyProfile(doc: JsonObject, source: JsonObject): Pair<JsonObject, String> {
        val all = doc.objects("profiles")
        val id = uniqueId(source.str("id") ?: "profile", all.mapNotNull { it.str("id") })
        val base = source.str("name").orEmpty().replace(Regex(" \\d+$"), ""); val names = all.mapNotNull { it.str("name")?.trim()?.lowercase() }
        var n = 2
        while ("$base $n".lowercase() in names) n++
        val p = source.with("id", JsonPrimitive(id)).with("name", JsonPrimitive("$base $n")).with("order", JsonPrimitive(all.size))
        return putProfile(doc, p) to id
    }

    fun removeProfile(doc: JsonObject, id: String): JsonObject {
        val out = doc.with("profiles", JsonArray(doc.objects("profiles").filterNot { it.str("id") == id }.map { p ->
            val m = p.obj("media"); if (m.none { (_, v) -> v == JsonPrimitive(id) }) p else p.with("media", JsonObject(m.filterValues { it != JsonPrimitive(id) }))
        }))
        return if (doc.str("default_profile_id") == id) out.with("default_profile_id", chat(out).firstOrNull()?.get("id") ?: JsonNull) else out
    }

    /** 대화에 쓰는 프로파일. 이미지·영상 모델은 도구로만 쓰이며 thinking 이 없다. 0.2.1 까지의 서버는 그 모델에도 "기본" 하나를 적었으므로 프로파일도 본다. */
    fun chat(doc: JsonObject) = profiles(doc).filter { it["thinking"] != null && modelOf(doc, it)?.objects("thinking").orEmpty().isNotEmpty() }

    /** 이 작업에 쓸 수 있는 이미지·영상 프로파일 */
    fun mediaProfiles(doc: JsonObject, task: dev.tether.core.model.MediaTask) = profiles(doc).filter { modelOf(doc, it)?.str("model") in task.models }

    /** 이미지·영상 작업에 쓸 프로파일을 정한다. null 이면 자동, "off" 면 쓰지 않는다. */
    fun pinMedia(doc: JsonObject, id: String, task: String, to: String?): JsonObject = profile(doc, id)?.let { p ->
        val m = p.obj("media"); putProfile(doc, p.with("media", JsonObject(if (to == null) m - task else m + (task to JsonPrimitive(to)))))
    } ?: doc

    fun setDefault(doc: JsonObject, id: String) = doc.with("default_profile_id", JsonPrimitive(id))

    /** 표시 순서를 [ids] 순서대로 다시 매긴다. */
    fun reorder(doc: JsonObject, ids: List<String>): JsonObject = doc.with("profiles", JsonArray(doc.objects("profiles").map {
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

    private fun put(list: List<JsonObject>, value: JsonObject): JsonArray {
        val i = list.indexOfFirst { it.str("id") == value.str("id") }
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
fun JsonObject.strings(key: String): List<String> = (this[key] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull } ?: emptyList()
