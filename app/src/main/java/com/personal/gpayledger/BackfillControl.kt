package com.personal.gpayledger

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Shared state between the UI and the accessibility service for the "import old payments" mode. */
object BackfillControl {
    private val _running = MutableStateFlow(false)
    val running = _running.asStateFlow()

    private val _status = MutableStateFlow("Idle. Imports older payments by opening each one in Google Pay.")
    val status = _status.asStateFlow()

    @Volatile
    var stopRequested = false

    /** Set by the service while it is connected. */
    @Volatile
    var starter: (() -> Unit)? = null

    fun start(): Boolean {
        val s = starter
        if (s == null) {
            _status.value = "Turn on the GPay Remark Reader accessibility switch first."
            return false
        }
        stopRequested = false
        _running.value = true
        _status.value = "Waiting for Google Pay. Open it and go to transaction history."
        s()
        return true
    }

    fun stop() {
        stopRequested = true
    }

    fun update(text: String) {
        _status.value = text
    }

    fun finish(text: String) {
        _running.value = false
        _status.value = text
    }
}
