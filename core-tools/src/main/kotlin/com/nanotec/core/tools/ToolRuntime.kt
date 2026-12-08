package com.nanotec.core.tools

import kotlinx.coroutines.async
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

data class ToolCall(
    val id: String,
    val name: String,
    val argumentsJson: String,
    val providerExecuted: Boolean = false
)

sealed interface ToolRuntimeResult {
    val callId: String
    data class Local(override val callId: String, val output: String) : ToolRuntimeResult
    data class ProviderExecuted(override val callId: String) : ToolRuntimeResult
}

/** Frontera de dispatch: su implementación debe validar entrada y autorizar en el servicio final. */
fun interface ToolDispatcher {
    suspend fun dispatch(call: ToolCall): String
}

class ToolRuntime(
    private val dispatcher: ToolDispatcher,
    maxConcurrency: Int = 4
) {
    private val semaphore = Semaphore(maxConcurrency)

    init { require(maxConcurrency > 0) { "maxConcurrency debe ser positivo" } }

    /** Ejecuta solo llamadas locales, con concurrencia acotada y resultados en orden de entrada. */
    suspend fun runTools(calls: List<ToolCall>): List<ToolRuntimeResult> = supervisorScope {
        calls.map { call ->
            async {
                if (call.providerExecuted) {
                    ToolRuntimeResult.ProviderExecuted(call.id)
                } else {
                    semaphore.withPermit {
                        ToolRuntimeResult.Local(call.id, dispatcher.dispatch(call))
                    }
                }
            }
        }.map { it.await() }
    }
}
