package com.personal.gpayledger

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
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

/** Records when the accessibility service connects/stops/crashes so we can see why it turned off. */
object ServiceHealth {
    private const val PREFS = "service_health"

    fun mark(context: Context, key: String, detail: String = "") {
        try {
            val stamp = SimpleDateFormat("dd MMM, h:mm:ss a", Locale.getDefault()).format(Date())
            val value = if (detail.isBlank()) stamp else "$stamp - $detail"
            context.applicationContext
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(key, value).apply()
        } catch (_: Throwable) {
        }
    }

    fun summary(context: Context): String {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        fun line(label: String, key: String) = "$label: ${prefs.getString(key, "never")}"
        return listOf(
            line("Connected", "connected"),
            line("Last scan", "last_event"),
            line("Unbound", "unbound"),
            line("Destroyed", "destroyed"),
            line("Backfill", "backfill"),
            line("Last error", "error")
        ).joinToString("\n")
    }
}
