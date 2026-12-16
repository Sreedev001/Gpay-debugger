package com.personal.gpayledger

import android.accessibilityservice.AccessibilityService
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class GPayReaderService : AccessibilityService() {

    companion object {
        private const val GPAY_PACKAGE = "com.google.android.apps.nbu.paisa.user"

        @Volatile
        var connected = false
    }

    private val db: LedgerDatabase by lazy { LedgerDatabase(applicationContext) }
    private var lastSavedSignature: String = ""

    private val ignoredRemarkLabels = setOf(
        "pay again",
        "completed",
        "paid",
        "received",
        "share",
        "split expense",
        "having issues?",
        "payment started",
        "processing"
    )

    private val datePattern = Regex(
        """\b\d{1,2}\s+(Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec)\s+\d{4}.*""",
        RegexOption.IGNORE_CASE
    )

    private val amountPattern = Regex("""^₹\s*([\d,]+(?:\.\d{1,2})?)$""")
    private val upiIdPattern = Regex("""^\d{10,16}$""")

    override fun onServiceConnected() {
        super.onServiceConnected()
        connected = true
        ServiceHealth.mark(this, "connected")
        KeepAliveService.start(this)
        Log.i("GPayLedger", "GPayReaderService connected")
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        connected = false
        ServiceHealth.mark(this, "unbound")
        Log.w("GPayLedger", "GPayReaderService unbound")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        connected = false
        ServiceHealth.mark(this, "destroyed")
        Log.w("GPayLedger", "GPayReaderService destroyed")
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // An uncaught exception here makes Android disable the service, so never let one escape.
        try {
            handleEvent(event)
        } catch (t: Throwable) {
            Log.e("GPayLedger", "Event handling failed", t)
            ServiceHealth.mark(this, "error", "${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun handleEvent(event: AccessibilityEvent?) {
        // Strictly ignore everything outside Google Pay (including GPay Ledger's own windows)
        val eventPkg = event?.packageName?.toString()
        val root = rootInActiveWindow ?: return
        val rootPkg = root.packageName?.toString()
        if (eventPkg != GPAY_PACKAGE && rootPkg != GPAY_PACKAGE) return
        if (rootPkg != GPAY_PACKAGE) return

        val texts = mutableListOf<String>()
        val debugLines = mutableListOf<String>()
        collectVisibleText(root, texts, debugLines)
        if (texts.isEmpty()) return
        ServiceHealth.mark(this, "last_event")

        val dumpBuilder = StringBuilder()
        dumpBuilder.appendLine("Accessibility scanned ${texts.size} nodes from GPay at ${currentTimestamp()}:")
        debugLines.forEachIndexed { index, s -> dumpBuilder.appendLine("[$index] $s") }

        val parsed = parseReceipt(texts)
        if (parsed != null) {
            dumpBuilder.appendLine()
            dumpBuilder.appendLine("--- PARSED MATCH ---")
            dumpBuilder.appendLine("Payee: ${parsed.payee} (${parsed.type})")
            dumpBuilder.appendLine("Amount: ₹${parsed.amount}")
            dumpBuilder.appendLine("Remark: '${parsed.remark}'")
            dumpBuilder.appendLine("Date: ${parsed.dateDisplay}")
            dumpBuilder.appendLine("UPI Ref: ${parsed.upiRef}")
            LedgerEvents.updateDebugDump(dumpBuilder.toString())

            if (parsed.signature != lastSavedSignature) {
                val changed = db.upsertCaptured(parsed)
                lastSavedSignature = parsed.signature
                if (changed) {
                    Log.d("GPayLedger", "Saved: $parsed")
                    LedgerEvents.notifyDataChanged()
                }
            }
        } else {
            LedgerEvents.updateDebugDump(dumpBuilder.toString())
        }
    }

    private fun parseReceipt(texts: List<String>): LedgerEntry? {
        val isCompletedScreen = texts.any {
            it.equals("Completed", ignoreCase = true) ||
                it.contains("Payment of ₹", ignoreCase = true) ||
                it.equals("UPI transaction ID", ignoreCase = true)
        }
        if (!isCompletedScreen) return null

        val amountIndex = texts.indexOfFirst { amountPattern.matches(it.trim()) }
        if (amountIndex == -1) return null

        val amountStr = amountPattern.find(texts[amountIndex].trim())?.groupValues?.get(1) ?: return null
        val amount = amountStr.replace(",", "").toDoubleOrNull() ?: return null

        var rawPayee = ""
        for (i in (amountIndex - 1) downTo maxOf(0, amountIndex - 3)) {
            val candidate = texts[i].trim()
            if (candidate.startsWith("To ", ignoreCase = true) ||
                candidate.startsWith("From ", ignoreCase = true)
            ) {
                rawPayee = candidate
                break
            }
        }
        if (rawPayee.isBlank() && amountIndex > 0) {
            rawPayee = texts[amountIndex - 1].trim()
        }

        val type = if (rawPayee.startsWith("From ", ignoreCase = true)) "CREDIT" else "DEBIT"
        val payee = rawPayee
            .removePrefix("To ")
            .removePrefix("to ")
            .removePrefix("From ")
            .removePrefix("from ")
            .trim()
            .ifBlank { "Unknown" }

        var remark = ""
        if (amountIndex + 1 < texts.size) {
            val candidate = texts[amountIndex + 1].trim()
            val isIgnored = ignoredRemarkLabels.contains(candidate.lowercase()) ||
                datePattern.matches(candidate) ||
                candidate.startsWith("₹") ||
                candidate.startsWith("Payment of", ignoreCase = true)
            if (!isIgnored) {
                remark = candidate
            }
        }

        val dateDisplay = texts.firstOrNull { datePattern.matches(it.trim()) }?.trim()
            ?: currentTimestamp()

        var upiRef = ""
        val upiLabelIndex = texts.indexOfFirst { it.equals("UPI transaction ID", ignoreCase = true) }
        if (upiLabelIndex != -1 && upiLabelIndex + 1 < texts.size) {
            val next = texts[upiLabelIndex + 1].trim()
            if (upiIdPattern.matches(next)) {
                upiRef = next
            }
        }

        val signature = "${payee.lowercase()}|${String.format(Locale.US, "%.2f", amount)}|${dateDisplay.lowercase()}"

        return LedgerEntry(
            signature = signature,
            payee = payee,
            amount = amount,
            type = type,
            remark = remark,
            category = CategoryGuesser.guess(remark, payee),
            dateDisplay = dateDisplay,
            upiRef = upiRef
        )
    }

    private fun collectVisibleText(
        node: AccessibilityNodeInfo?,
        out: MutableList<String>,
        debugOut: MutableList<String>,
        depth: Int = 0
    ) {
        if (node == null || depth > 40 || out.size > 1500) return
        val text = node.text?.toString()?.trim()
        val desc = node.contentDescription?.toString()?.trim()

        if (!text.isNullOrEmpty()) {
            out.add(text)
            debugOut.add("[text] $text")
        }
        if (!desc.isNullOrEmpty() && desc != text) {
            out.add(desc)
            debugOut.add("[desc] $desc")
        }
        for (i in 0 until node.childCount) {
            collectVisibleText(node.getChild(i), out, debugOut, depth + 1)
        }
    }

    private fun currentTimestamp(): String {
        return SimpleDateFormat("dd MMM yyyy, h:mm a", Locale.getDefault()).format(Date())
    }

    override fun onInterrupt() {
        ServiceHealth.mark(this, "unbound", "interrupted")
    }
}
