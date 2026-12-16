package com.personal.gpayledger

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class GPayReaderService : AccessibilityService() {

    companion object {
        private const val GPAY_PACKAGE = "com.google.android.apps.nbu.paisa.user"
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
        ServiceHealth.mark(this, "connected")
        BackfillControl.starter = { handler.post { beginBackfill() } }
        Log.i("GPayLedger", "GPayReaderService connected")
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        BackfillControl.starter = null
        if (BackfillControl.running.value) finishBackfill("Service stopped")
        ServiceHealth.mark(this, "unbound")
        Log.w("GPayLedger", "GPayReaderService unbound")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        BackfillControl.starter = null
        handler.removeCallbacksAndMessages(null)
        if (BackfillControl.running.value) BackfillControl.finish("Service stopped")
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

            persist(parsed)
        } else {
            LedgerEvents.updateDebugDump(dumpBuilder.toString())
        }
    }

    private fun persist(parsed: LedgerEntry) {
        if (parsed.signature == lastSavedSignature) return
        val changed = db.upsertCaptured(parsed)
        lastSavedSignature = parsed.signature
        if (changed) {
            Log.d("GPayLedger", "Saved: $parsed")
            LedgerEvents.notifyDataChanged()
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


    // ------------------------------------------------------------------
    // Backfill: walks Google Pay's transaction history, opens each payment
    // so the normal receipt reader logs it, then goes back and continues.
    // ------------------------------------------------------------------

    private enum class BfState { WAIT_GPAY, LIST, WAIT_RECEIPT, WAIT_BACK }

    private class Row(val key: String, val node: AccessibilityNodeInfo)

    private val handler = Handler(Looper.getMainLooper())
    private var bfState = BfState.WAIT_GPAY
    private var bfStateSince = 0L
    private var bfStartedAt = 0L
    private var bfLastInGpay = 0L
    private var bfOpened = 0
    private var bfSaved = 0
    private var bfNoNewScrolls = 0
    private var bfExtraBacks = 0
    private val bfVisited = HashSet<String>()

    private val bfTick = object : Runnable {
        override fun run() {
            try {
                backfillStep()
            } catch (t: Throwable) {
                Log.e("GPayLedger", "Backfill step failed", t)
                ServiceHealth.mark(this@GPayReaderService, "error", "backfill ${t.javaClass.simpleName}: ${t.message}")
                finishBackfill("Stopped by an error: ${t.javaClass.simpleName}")
            }
            if (BackfillControl.running.value) handler.postDelayed(this, 900)
        }
    }

    private fun beginBackfill() {
        bfVisited.clear()
        bfOpened = 0
        bfSaved = 0
        bfNoNewScrolls = 0
        bfExtraBacks = 0
        bfStartedAt = SystemClock.uptimeMillis()
        bfLastInGpay = bfStartedAt
        setBfState(BfState.WAIT_GPAY)
        handler.removeCallbacks(bfTick)
        handler.postDelayed(bfTick, 900)
    }

    private fun setBfState(state: BfState) {
        bfState = state
        bfStateSince = SystemClock.uptimeMillis()
    }

    private fun finishBackfill(reason: String) {
        handler.removeCallbacks(bfTick)
        val msg = "$reason. Opened $bfOpened, saved $bfSaved."
        BackfillControl.finish(msg)
        ServiceHealth.mark(this, "backfill", msg)
        try {
            Toast.makeText(applicationContext, "GPay Ledger: $msg", Toast.LENGTH_LONG).show()
        } catch (_: Throwable) {
        }
    }

    private fun backfillStep() {
        val now = SystemClock.uptimeMillis()
        if (BackfillControl.stopRequested) return finishBackfill("Stopped")
        if (now - bfStartedAt > 30 * 60_000L) return finishBackfill("Time limit reached")
        if (bfOpened >= 500) return finishBackfill("Reached 500 payments")

        val root = rootInActiveWindow
        val inGpay = root?.packageName?.toString() == GPAY_PACKAGE
        if (!inGpay || root == null) {
            if (bfState == BfState.WAIT_GPAY) {
                if (now - bfStartedAt > 3 * 60_000L) finishBackfill("Google Pay was not opened")
            } else if (now - bfLastInGpay > 20_000L) {
                finishBackfill("Google Pay left the screen")
            }
            return
        }
        bfLastInGpay = now

        val texts = mutableListOf<String>()
        collectVisibleText(root, texts, mutableListOf())
        val parsed = parseReceipt(texts)
        val rows = if (parsed == null) findRows(root) else emptyList()
        val waited = now - bfStateSince

        when (bfState) {
            BfState.WAIT_GPAY -> {
                if (parsed != null) {
                    performGlobalAction(GLOBAL_ACTION_BACK)
                } else if (rows.isNotEmpty()) {
                    BackfillControl.update("Reading history...")
                    setBfState(BfState.LIST)
                } else if (now - bfStartedAt > 3 * 60_000L) {
                    finishBackfill("No transaction list found")
                }
            }

            BfState.LIST -> {
                if (parsed != null) {
                    // A receipt is already showing (e.g. opened earlier); log it and go back.
                    persist(parsed)
                    performGlobalAction(GLOBAL_ACTION_BACK)
                    setBfState(BfState.WAIT_BACK)
                    return
                }
                val next = rows.firstOrNull { it.key !in bfVisited }
                if (next != null) {
                    bfNoNewScrolls = 0
                    bfVisited.add(next.key)
                    bfOpened++
                    BackfillControl.update("Reading history... opened $bfOpened, saved $bfSaved")
                    if (tapNode(next.node)) setBfState(BfState.WAIT_RECEIPT)
                } else {
                    val scroller = findScrollable(root)
                    if (scroller == null || bfNoNewScrolls >= 4) {
                        finishBackfill("Reached the end of history")
                    } else {
                        bfNoNewScrolls++
                        scroller.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                    }
                }
            }

            BfState.WAIT_RECEIPT -> {
                if (parsed != null) {
                    persist(parsed)
                    bfSaved++
                    bfExtraBacks = 0
                    performGlobalAction(GLOBAL_ACTION_BACK)
                    setBfState(BfState.WAIT_BACK)
                } else if (waited > 5000) {
                    if (rows.isNotEmpty()) {
                        // Tap did nothing; we are still on the list. Skip this row.
                        setBfState(BfState.LIST)
                    } else {
                        performGlobalAction(GLOBAL_ACTION_BACK)
                        setBfState(BfState.WAIT_BACK)
                    }
                }
            }

            BfState.WAIT_BACK -> {
                if (parsed == null && rows.isNotEmpty()) {
                    setBfState(BfState.LIST)
                } else if (waited > 3000) {
                    if (++bfExtraBacks > 3) return finishBackfill("Lost track of the screen")
                    performGlobalAction(GLOBAL_ACTION_BACK)
                    setBfState(BfState.WAIT_BACK)
                }
            }
        }
    }

    /** Rows of the history list: clickable containers that show a rupee amount. */
    private fun findRows(root: AccessibilityNodeInfo): List<Row> {
        val result = LinkedHashMap<String, Row>()
        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 40) return
            val text = node.text?.toString().orEmpty()
            val desc = node.contentDescription?.toString().orEmpty()
            if (text.contains("₹") || desc.contains("₹")) {
                var anc: AccessibilityNodeInfo? = node
                var hops = 0
                while (anc != null && !anc.isClickable && hops < 6) {
                    anc = anc.parent
                    hops++
                }
                if (anc != null && anc.isClickable) {
                    val parts = mutableListOf<String>()
                    collectVisibleText(anc, parts, mutableListOf())
                    if (parts.size in 2..15) {
                        val key = parts.joinToString("|")
                        if (!result.containsKey(key)) result[key] = Row(key, anc)
                    }
                }
            }
            for (i in 0 until node.childCount) walk(node.getChild(i), depth + 1)
        }
        walk(root, 0)
        return result.values.toList()
    }

    private fun findScrollable(root: AccessibilityNodeInfo?, depth: Int = 0): AccessibilityNodeInfo? {
        if (root == null || depth > 40) return null
        if (root.isScrollable && root.childCount > 2) return root
        for (i in 0 until root.childCount) {
            val found = findScrollable(root.getChild(i), depth + 1)
            if (found != null) return found
        }
        return null
    }

    private fun tapNode(node: AccessibilityNodeInfo): Boolean {
        if (node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
        val r = Rect()
        node.getBoundsInScreen(r)
        if (r.isEmpty) return false
        val path = Path().apply { moveTo(r.exactCenterX(), r.exactCenterY()) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 60))
            .build()
        return dispatchGesture(gesture, null, null)
    }

    override fun onInterrupt() {
        ServiceHealth.mark(this, "unbound", "interrupted")
    }
}
