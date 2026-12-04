package com.cattailsw.nanidroid.introspection

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withTimeout

@OptIn(ExperimentalCoroutinesApi::class)
class ReflexTestDriver<S>(
    private val scope: TestScope,
    private val state: StateFlow<S>,
    private val snapshot: () -> IntrospectionNode
) {
    fun focused(): IntrospectionNode {
        scope.runCurrent()
        var node = snapshot()
        while (true) node = node.child ?: return node
    }

    fun dispatch(name: String, parameters: Map<String, IntrospectionValue> = emptyMap()): Boolean =
        focused().dispatch(name, parameters)

    suspend fun settle(predicate: (S) -> Boolean): S {
        scope.runCurrent()
        return withTimeout(5_000) { state.first(predicate) }
    }
}
