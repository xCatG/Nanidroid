package com.cattailsw.nanidroid.introspection

import com.cattailsw.nanidroid.introspection.IntrospectionValue.Arr
import com.cattailsw.nanidroid.introspection.IntrospectionValue.Bool
import com.cattailsw.nanidroid.introspection.IntrospectionValue.Null
import com.cattailsw.nanidroid.introspection.IntrospectionValue.Num
import com.cattailsw.nanidroid.introspection.IntrospectionValue.Obj
import com.cattailsw.nanidroid.introspection.IntrospectionValue.Str
import org.junit.Assert.assertEquals
import org.junit.Test

class IntrospectionJsonTest {
    @Test
    fun preservesOrderLongsAndAllControlCharacters() {
        val controls = (0..31).joinToString("") { it.toChar().toString() }
        val value = Obj(
            linkedMapOf(
                "a\"" to Str(controls + "\"\\雪"),
                "z" to Arr(listOf(Num(Long.MAX_VALUE), Num(Long.MIN_VALUE), Bool(false), Null))
            )
        )
        val escaped = (0..31).joinToString("") { "\\u" + it.toString(16).padStart(4, '0') }
        assertEquals(
            "{\"a\\\"\":\"${escaped}\\\"\\\\雪\",\"z\":[9223372036854775807,-9223372036854775808,false,null]}",
            value.toJson()
        )
    }

    @Test
    fun snapshotOwnsCopiesOfObjectAndArrayInputs() {
        val items = mutableListOf<IntrospectionValue>(Str("original"))
        val fields = linkedMapOf<String, IntrospectionValue>("array" to Arr(items))
        val snapshot = Obj(fields)
        items[0] = Str("replacement")
        fields.clear()
        assertEquals("{\"array\":[\"original\"]}", snapshot.toJson())
    }
}
