package com.cattailsw.nanidroid.introspection

import java.util.Collections

sealed interface IntrospectionValue {
    class Obj(values: Map<String, IntrospectionValue>) : IntrospectionValue {
        val values: Map<String, IntrospectionValue> = Collections.unmodifiableMap(LinkedHashMap(values))
    }

    class Arr(values: List<IntrospectionValue>) : IntrospectionValue {
        val values: List<IntrospectionValue> = Collections.unmodifiableList(ArrayList(values))
    }

    data class Str(val value: String) : IntrospectionValue
    data class Num(val value: Long) : IntrospectionValue
    data class Bool(val value: Boolean) : IntrospectionValue
    data object Null : IntrospectionValue

    fun toJson(): String = buildString { appendJson(this@IntrospectionValue) }
}

private fun StringBuilder.appendJson(value: IntrospectionValue) {
    when (value) {
        is IntrospectionValue.Obj -> {
            append('{')
            value.values.entries.forEachIndexed { index, (name, field) ->
                if (index > 0) append(',')
                appendQuoted(name)
                append(':')
                appendJson(field)
            }
            append('}')
        }
        is IntrospectionValue.Arr -> {
            append('[')
            value.values.forEachIndexed { index, element ->
                if (index > 0) append(',')
                appendJson(element)
            }
            append(']')
        }
        is IntrospectionValue.Str -> appendQuoted(value.value)
        is IntrospectionValue.Num -> append(value.value)
        is IntrospectionValue.Bool -> append(value.value)
        IntrospectionValue.Null -> append("null")
    }
}

private fun StringBuilder.appendQuoted(value: String) {
    append('"')
    value.forEach { character ->
        when {
            character == '"' || character == '\\' -> append('\\').append(character)
            character < ' ' || character.isSurrogate() -> {
                append("\\u")
                append(character.code.toString(16).padStart(4, '0'))
            }
            else -> append(character)
        }
    }
    append('"')
}
