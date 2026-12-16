package com.personal.gpayledger

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

data class LedgerEntry(
    val id: Long = 0,
    val signature: String,
    val payee: String,
    val amount: Double,
    val type: String = "DEBIT", // DEBIT or CREDIT
    val remark: String = "",
    val category: String = "General",
    val dateDisplay: String = "",
    val upiRef: String = "",
    val createdAt: Long = System.currentTimeMillis()
)

object LedgerEvents {
    private val _dataChanged = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val dataChanged = _dataChanged.asSharedFlow()

    private val _lastDebugDump = MutableStateFlow(
        "No receipt scanned yet.\nShare a Google Pay receipt to GPay Ledger, import a screenshot, or open a receipt with Accessibility enabled."
    )
    val lastDebugDump = _lastDebugDump.asStateFlow()

    fun notifyDataChanged() {
        _dataChanged.tryEmit(Unit)
    }

    fun updateDebugDump(text: String) {
        _lastDebugDump.value = text
    }
}

object CategoryGuesser {
    fun guess(remark: String, payee: String): String {
        val text = "$remark $payee".lowercase()
        return when {
            listOf("grocery", "groceries", "veg", "fruit", "milk", "mart", "supermarket", "provision").any { text.contains(it) } -> "Groceries"
            listOf("petrol", "diesel", "fuel", "indian oil", "nayara", "hpcl", "bpcl", "pump").any { text.contains(it) } -> "Fuel"
            listOf("food", "hotel", "tea", "coffee", "snack", "bakery", "restaurant", "lunch", "dinner", "breakfast").any { text.contains(it) } -> "Food"
            listOf("kseb", "electric", "water", "recharge", "jio", "bsnl", "vi ", "airtel", "bill", "wifi", "broadband").any { text.contains(it) } -> "Bills & Utilities"
            listOf("medical", "pharmacy", "hospital", "doctor", "medicine", "clinic", "lab").any { text.contains(it) } -> "Medical"
            listOf("bus", "ksrtc", "auto", "uber", "ticket", "train", "travel", "toll").any { text.contains(it) } -> "Travel"
            listOf("home", "rent", "hardware", "repair", "plumber", "paint").any { text.contains(it) } -> "Home"
            else -> "General"
        }
    }
}
