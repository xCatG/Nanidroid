package com.cattailsw.nanidroid.introspection

import java.util.Collections

class IntrospectionActionSpec(name: String, parameters: Map<String, String> = emptyMap()) {
    val name: String = name
    val parameters: Map<String, String> = Collections.unmodifiableMap(LinkedHashMap(parameters))
}

class IntrospectionNode(
    val name: String,
    val state: IntrospectionValue.Obj,
    actions: List<IntrospectionActionSpec>,
    val child: IntrospectionNode?,
    val snapshotVersion: Long,
    private val dispatch: (String, Map<String, IntrospectionValue>) -> Boolean
) {
    val actions: List<IntrospectionActionSpec> = Collections.unmodifiableList(ArrayList(actions))

    fun dispatch(name: String, parameters: Map<String, IntrospectionValue> = emptyMap()): Boolean =
        dispatch.invoke(name, parameters)
}
