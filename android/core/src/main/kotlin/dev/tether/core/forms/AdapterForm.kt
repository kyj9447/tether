package dev.tether.core.forms

import dev.tether.core.model.Adapter
import dev.tether.core.model.AdapterField
import dev.tether.core.model.Issue
import dev.tether.core.model.with
import dev.tether.core.model.without
import kotlinx.serialization.json.*

/** 화면이 편집하는 값. 숫자는 입력 중인 글자를 그대로 유지하려고 문자열로 둔다. */
sealed interface FieldValue {
    data class Text(val text: String) : FieldValue
    data class Bool(val value: Boolean) : FieldValue
    data class Items(val items: List<String>) : FieldValue
    data class Pairs(val pairs: List<Pair<String, String>>) : FieldValue
}

/** adapter.list 의 필드 설명만으로 설정 양식을 만든다. 어댑터 이름을 아는 코드는 어디에도 없다. */
object AdapterForm {
    fun groups(adapter: Adapter): List<Pair<String, List<AdapterField>>> =
        adapter.fields.groupBy { it.group.orEmpty() }.toList()

    fun defaults(adapter: Adapter): JsonObject = buildJsonObject {
        adapter.fields.forEach { f -> f.default?.takeIf { it !is JsonNull }?.let { put(f.key, it) } }
    }

    fun read(field: AdapterField, settings: JsonObject): FieldValue {
        val v = settings[field.key] ?: field.default ?: JsonNull
        return when (field.type) {
            "bool" -> FieldValue.Bool((v as? JsonPrimitive)?.booleanOrNull ?: false)
            "string_list" -> FieldValue.Items((v as? JsonArray)?.map { (it as? JsonPrimitive)?.contentOrNull ?: it.toString() } ?: emptyList())
            "string_map" -> FieldValue.Pairs((v as? JsonObject)?.map { (k, x) -> k to ((x as? JsonPrimitive)?.contentOrNull ?: x.toString()) } ?: emptyList())
            else -> FieldValue.Text(when (v) { is JsonNull -> ""; is JsonPrimitive -> v.content; else -> v.toString() })
        }
    }

    /** 값을 설정에 반영한다. 형식이 틀린 숫자는 문자열 그대로 두어 서버 검사에서도 걸리게 한다. */
    fun write(field: AdapterField, value: FieldValue, settings: JsonObject): JsonObject = when (value) {
        is FieldValue.Bool -> settings.with(field.key, JsonPrimitive(value.value))
        is FieldValue.Items -> settings.with(field.key, JsonArray(value.items.map { JsonPrimitive(it) }))
        is FieldValue.Pairs -> settings.with(field.key, JsonObject(value.pairs.filter { it.first.isNotBlank() }.associate { it.first to JsonPrimitive(it.second) }))
        is FieldValue.Text -> {
            val t = value.text
            when {
                t.isBlank() && field.type != "string" -> if (field.default == null || field.default is JsonNull) settings.without(field.key) else settings.with(field.key, JsonNull)
                field.type == "int" -> settings.with(field.key, t.trim().toLongOrNull()?.let { JsonPrimitive(it) } ?: JsonPrimitive(t))
                field.type == "float" -> settings.with(field.key, t.trim().toDoubleOrNull()?.takeIf { it.isFinite() }?.let { JsonPrimitive(it) } ?: JsonPrimitive(t))
                field.type == "enum" -> settings.with(field.key, field.options?.firstOrNull { optionText(it.value) == t }?.value ?: JsonPrimitive(t))
                else -> settings.with(field.key, JsonPrimitive(t))
            }
        }
    }

    fun optionText(v: JsonElement) = (v as? JsonPrimitive)?.content ?: v.toString()

    /** 서버에 묻기 전에 바로 보여 줄 수 있는 오류. 최종 판단은 config.validate 가 한다. */
    fun check(field: AdapterField, settings: JsonObject): String? {
        val v = settings[field.key]
        val empty = v == null || v is JsonNull || (v is JsonPrimitive && v.content.isBlank()) || (v is JsonArray && v.isEmpty())
        if (empty) return if (field.required && (field.default == null || field.default is JsonNull)) "필수 항목입니다." else null
        val num = when (field.type) {
            "int" -> (v as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull?.toDouble() ?: return "정수를 입력하세요."
            "float" -> (v as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull ?: return "숫자를 입력하세요."
            "enum" -> { val o = field.options; return if (o != null && o.none { it.value == v }) "목록에 있는 값을 고르세요." else null }
            else -> return null
        }
        val min = field.min; val max = field.max
        return when {
            min != null && num < min -> "${fmt(min)} 이상이어야 합니다."
            max != null && num > max -> "${fmt(max)} 이하여야 합니다."
            else -> null
        }
    }

    private fun fmt(d: Double) = if (d == Math.rint(d) && Math.abs(d) < 1e15) d.toLong().toString() else d.toString()

    /** `/profiles/2/settings/slots` 같은 포인터가 가리키는 문제를 골라낸다. 하위 경로도 포함한다. */
    fun issuesAt(issues: List<Issue>, pointer: String): List<Issue> = issues.filter { it.path == pointer || it.path.startsWith("$pointer/") }
}
