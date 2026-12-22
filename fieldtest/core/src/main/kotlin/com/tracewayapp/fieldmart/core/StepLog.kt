package com.tracewayapp.fieldmart.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap

/** A gesture may finish before or after its step is recorded, including during a later checkpoint. */
class StepLog {
    private data class Entry(val step: Step, val start: Long, val late: Long, val detail: String)
    private val entries = ArrayList<Entry>()
    private val failures = ConcurrentHashMap<Int, String>()

    fun record(step: Step, start: Long, late: Long, detail: String) {
        entries += Entry(step, start, late, detail)
    }

    fun fail(step: Step, reason: String) {
        failures[step.index] = reason
    }

    val hasFailures get() = failures.isNotEmpty()

    /** Called after the last gesture has finished. */
    fun toJson() = JsonArray(entries.map { (step, start, late, detail) ->
        val failure = failures[step.index]
        buildJsonObject {
            put("i", step.index)
            put("do", step.action)
            step.id?.let { put("id", it) }
            step.name?.let { put("name", it) }
            put("t", step.t)
            put("startEpochMs", start)
            put("lateMs", late)
            put("ok", failure == null)
            put("detail", failure ?: detail)
        }
    })
}
