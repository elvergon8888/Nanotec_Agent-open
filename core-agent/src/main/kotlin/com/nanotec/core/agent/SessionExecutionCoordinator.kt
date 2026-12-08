package com.nanotec.core.agent

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/** Coordina registro, ejecución e interrupción de todos los Jobs sin carreras de admisión. */
class SessionExecutionCoordinator(
    private val memory: SessionMemoryPort,
    private val agentLoop: AgentLoop,
    private val scope: CoroutineScope
) {
    private data class SessionLifecycle(
        val jobs: CopyOnWriteArrayList<Job> = CopyOnWriteArrayList(),
        val drainMutex: Mutex = Mutex(),
        val interruptMutex: Mutex = Mutex(),
        var acceptingWake: Boolean = true
    )

    private val lifecycles = ConcurrentHashMap<String, SessionLifecycle>()
    private val eventsSink = ConcurrentHashMap<String, MutableSharedFlow<AgentLoopEvent>>()

    fun observeEvents(sessionId: String): SharedFlow<AgentLoopEvent> =
        eventsSink.computeIfAbsent(sessionId) { MutableSharedFlow(extraBufferCapacity = 64) }.asSharedFlow()

    fun activeJobCount(sessionId: String): Int {
        val state = lifecycles[sessionId] ?: return 0
        return synchronized(state) { state.jobs.size }
    }

    internal fun isAcceptingWake(sessionId: String): Boolean {
        val state = lifecycles[sessionId] ?: return true
        return synchronized(state) { state.acceptingWake }
    }

    fun wake(
        sessionId: String,
        projectId: String?,
        projectRoot: String?,
        agentProfile: String,
        modelId: String,
        allowedActions: Set<String>? = null
    ): Job {
        val state = lifecycles.computeIfAbsent(sessionId) { SessionLifecycle() }
        return synchronized(state) {
            if (!state.acceptingWake) {
                throw CancellationException("La sesión está interrumpiéndose; reintente al finalizar")
            }
            val job = scope.launch(start = CoroutineStart.LAZY) {
                state.drainMutex.withLock {
                    drain(sessionId, projectId, projectRoot, agentProfile, modelId, allowedActions)
                }
            }
            state.jobs.add(job)
            job.invokeOnCompletion {
                synchronized(state) { state.jobs.remove(job) }
            }
            job.start()
            job
        }
    }

    fun resume(
        sessionId: String,
        projectId: String?,
        projectRoot: String?,
        agentProfile: String,
        modelId: String
    ): Job {
        val state = lifecycles[sessionId]
        val active = state?.let { lifecycle ->
            synchronized(lifecycle) { lifecycle.jobs.firstOrNull { it.isActive } }
        }
        return active ?: wake(sessionId, projectId, projectRoot, agentProfile, modelId)
    }

    suspend fun drain(
        sessionId: String,
        projectId: String?,
        projectRoot: String?,
        agentProfile: String,
        modelId: String,
        allowedActions: Set<String>? = null
    ) {
        val sink = eventsSink.computeIfAbsent(sessionId) { MutableSharedFlow(extraBufferCapacity = 64) }
        val pending = memory.listPendingInputs(sessionId)
        for (input in pending) {
            currentCoroutineContext().ensureActive()
            agentLoop.runTurn(
                sessionId, projectId, projectRoot, agentProfile, input, modelId, allowedActions
            ).collect { event -> sink.emit(event) }
            memory.markInputDrained(sessionId, input)
        }
    }

    suspend fun interrupt(sessionId: String) {
        val state = lifecycles.computeIfAbsent(sessionId) { SessionLifecycle() }
        state.interruptMutex.withLock {
            synchronized(state) { state.acceptingWake = false }
            try {
                val snapshot = synchronized(state) { state.jobs.toList() }
                snapshot.forEach {
                    it.cancel(CancellationException("Interrumpido por SessionExecutionCoordinator"))
                }
                awaitIdle(sessionId)
            } finally {
                synchronized(state) { state.acceptingWake = true }
            }
        }
    }

    suspend fun awaitIdle(sessionId: String) {
        val state = lifecycles[sessionId] ?: return
        while (true) {
            val snapshot = synchronized(state) { state.jobs.toList() }
            if (snapshot.isEmpty()) return
            snapshot.joinAll()
        }
    }
}
