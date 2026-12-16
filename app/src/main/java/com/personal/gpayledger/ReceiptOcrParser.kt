package com.personal.gpayledger

import android.content.Context
import android.net.Uri
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object ReceiptOcrParser {

    private val recognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    private val datePattern = Regex(
        """\b\d{1,2}\s+(Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec)\s+\d{4}.*""",
        RegexOption.IGNORE_CASE
    )

    // Matches "Payment of ₹80 completed", "Payment of 80 completed", "Payment of R80 completed", etc.
    private val paymentOfPattern = Regex(
        """Payment\s+of\s+[^\d\s]{0,3}\s*([\d,]+(?:\.\d{1,2})?)""",
        RegexOption.IGNORE_CASE
    )

    // Matches standalone amount lines like "₹65", "₹ 1,250.00", "Rs. 80", "R80", or "80"
    private val amountLinePattern = Regex(
        """^(?:₹|Rs\.?|INR|[R?¥€£$])?\s*([\d,]+(?:\.\d{1,2})?)$""",
        RegexOption.IGNORE_CASE
    )

    private val upiIdPattern = Regex("""\b\d{10,16}\b""")

    private val stopRemarkWords = setOf(
        "pay again",
        "completed",
        "paid",
        "received",
        "share",
        "split expense",
        "having issues?",
        "having issues",
        "payment started",
        "processing",
        "failed",
        "google pay",
        "g pay"
    )

    fun parseFromUri(
        context: Context,
        uri: Uri,
        onResult: (LedgerEntry?, String) -> Unit
    ) {
        try {
            val image = InputImage.fromFilePath(context, uri)
            recognizer.process(image)
                .addOnSuccessListener { visionText ->
                    // Sort all detected lines top-to-bottom by vertical Y coordinate
                    val sortedLines = visionText.textBlocks
                        .flatMap { it.lines }
                        .sortedBy { it.boundingBox?.top ?: 0 }
                        .map { it.text.trim() }
                        .filter { it.isNotEmpty() }

                    val dump = StringBuilder()
                    dump.appendLine("OCR scanned ${sortedLines.size} lines at ${currentTimestamp()}:")
                    sortedLines.forEachIndexed { i, line -> dump.appendLine("[$i] $line") }

                    val parsed = parseLines(sortedLines)
                    if (parsed != null) {
                        dump.appendLine()
                        dump.appendLine("--- OCR PARSED MATCH ---")
                        dump.appendLine("Payee: ${parsed.payee} (${parsed.type})")
                        dump.appendLine("Amount: ₹${parsed.amount}")
                        dump.appendLine("Remark: '${parsed.remark}'")
                        dump.appendLine("Date: ${parsed.dateDisplay}")
                        dump.appendLine("UPI Ref: ${parsed.upiRef}")
                    } else {
                        dump.appendLine()
                        dump.appendLine("--- NO RECEIPT MATCH ---")
                    }
                    LedgerEvents.updateDebugDump(dump.toString())
                    onResult(parsed, dump.toString())
                }
                .addOnFailureListener { e ->
                    val msg = "OCR failed: ${e.message}"
                    LedgerEvents.updateDebugDump(msg)
                    onResult(null, msg)
                }
        } catch (e: Exception) {
            val msg = "Could not open image: ${e.message}"
            LedgerEvents.updateDebugDump(msg)
            onResult(null, msg)
        }
    }

    fun parseLines(lines: List<String>): LedgerEntry? {
        if (lines.isEmpty()) return null

        // 1. Find payee line ("To SALINI VINOD", "From ...")
        val payeeIndex = lines.indexOfFirst {
            it.startsWith("To ", ignoreCase = true) ||
                it.startsWith("From ", ignoreCase = true) ||
                it.startsWith("Paid to ", ignoreCase = true) ||
                it.startsWith("Received from ", ignoreCase = true)
        }

        // 2. Check "Payment of ₹80 completed" line as a high-accuracy amount cross-check
        var confirmedAmount: Double? = null
        for (line in lines) {
            val m = paymentOfPattern.find(line)
            if (m != null) {
                confirmedAmount = m.groupValues[1].replace(",", "").toDoubleOrNull()
                if (confirmedAmount != null) break
            }
        }

        // 3. Find the main amount line (usually 1-2 lines below payeeIndex)
        var amountIndex = -1
        var parsedAmount: Double? = null

        val searchStart = if (payeeIndex != -1) payeeIndex + 1 else 0
        val searchEnd = if (payeeIndex != -1) minOf(lines.size, payeeIndex + 4) else lines.size

        for (i in searchStart until searchEnd) {
            val line = lines[i]
            val candidate = extractAmountFromLine(line, confirmedAmount)
            if (candidate != null) {
                amountIndex = i
                parsedAmount = candidate
                break
            }
        }

        // Fallback: scan whole receipt if not found right below payee
        if (parsedAmount == null) {
            for (i in lines.indices) {
                val line = lines[i]
                if (line.contains("₹") || line.startsWith("Rs", ignoreCase = true)) {
                    val candidate = extractAmountFromLine(line, confirmedAmount)
                    if (candidate != null) {
                        amountIndex = i
                        parsedAmount = candidate
                        break
                    }
                }
            }
        }

        // Use confirmedAmount from "Payment of ₹XX completed" when available (avoids OCR misreading ₹ as a digit)
        val finalAmount = confirmedAmount ?: parsedAmount ?: return null

        // 4. Extract Payee and DEBIT/CREDIT
        val rawPayee = when {
            payeeIndex != -1 -> lines[payeeIndex]
            amountIndex > 0 -> lines[amountIndex - 1]
            else -> "Unknown"
        }
        val isCredit = rawPayee.startsWith("From ", ignoreCase = true) ||
            rawPayee.startsWith("Received from ", ignoreCase = true) ||
            lines.any { it.contains("received", ignoreCase = true) && it.contains("₹") }

        val type = if (isCredit) "CREDIT" else "DEBIT"
        val payee = rawPayee
            .replace(Regex("^(To|From|Paid to|Received from)\\s+", RegexOption.IGNORE_CASE), "")
            .trim()
            .ifBlank { "Unknown" }

        // 5. Extract Remark: appears strictly between the big amount line and "Pay again" / "Completed" / Date
        val remarkParts = mutableListOf<String>()
        if (amountIndex != -1) {
            for (i in (amountIndex + 1) until minOf(lines.size, amountIndex + 5)) {
                val candidate = lines[i].trim()
                val lower = candidate.lowercase()

                val isStop = stopRemarkWords.any { lower == it || lower.startsWith(it) } ||
                    datePattern.matches(candidate) ||
                    lower.startsWith("payment of") ||
                    lower.startsWith("upi transaction") ||
                    lower.contains("bank") && candidate.any { it.isDigit() }

                if (isStop) break

                // Ignore tiny OCR artifacts like a single icon symbol ("✓", "v", "o")
                if (candidate.length >= 2 && candidate.any { it.isLetterOrDigit() }) {
                    remarkParts.add(candidate)
                }
            }
        }
        val remark = remarkParts.joinToString(" ").trim()

        // 6. Date/Time
        val dateDisplay = lines.firstOrNull { datePattern.matches(it) } ?: currentTimestamp()

        // 7. UPI Transaction ID (if present)
        var upiRef = ""
        val upiLabelIndex = lines.indexOfFirst { it.contains("UPI transaction ID", ignoreCase = true) }
        if (upiLabelIndex != -1 && upiLabelIndex + 1 < lines.size) {
            val match = upiIdPattern.find(lines[upiLabelIndex + 1])
            if (match != null) upiRef = match.value
        }

        val signature = "${payee.lowercase()}|${String.format(Locale.US, "%.2f", finalAmount)}|${dateDisplay.lowercase()}"

        return LedgerEntry(
            signature = signature,
            payee = payee,
            amount = finalAmount,
            type = type,
            remark = remark,
            category = CategoryGuesser.guess(remark, payee),
            dateDisplay = dateDisplay,
            upiRef = upiRef
        )
    }

    private fun extractAmountFromLine(line: String, confirmedAmount: Double?): Double? {
        val cleaned = line.trim()
        // Reject status bar clock (e.g. "9:18") or battery ("71%") or dates
        if (cleaned.contains(":") || cleaned.contains("%") || datePattern.matches(cleaned)) return null

        val m = amountLinePattern.find(cleaned)
        if (m != null) {
            val value = m.groupValues[1].replace(",", "").toDoubleOrNull()
            if (value != null && value > 0.0) {
                // ML Kit Latin sometimes reads "₹80" as "780" or "280" or "380" (leading digit artifact)
                if (confirmedAmount != null && value != confirmedAmount) {
                    val strVal = m.groupValues[1].replace(",", "")
                    val strConf = if (confirmedAmount % 1.0 == 0.0) {
                        confirmedAmount.toInt().toString()
                    } else {
                        String.format(Locale.US, "%.2f", confirmedAmount)
                    }
                    if (strVal.endsWith(strConf) && strVal.length == strConf.length + 1) {
                        return confirmedAmount
                    }
                }
                return value
            }
        }

        // If ML Kit read "₹80" as something like "F80" or "Z80"
        if (confirmedAmount != null) {
            val digitsOnly = cleaned.replace(Regex("[^0-9.]"), "")
            val num = digitsOnly.toDoubleOrNull()
            if (num != null && (num == confirmedAmount || digitsOnly.endsWith(confirmedAmount.toInt().toString()))) {
                return confirmedAmount
            }
        }
        return null
    }

    private fun currentTimestamp(): String {
        return SimpleDateFormat("dd MMM yyyy, h:mm a", Locale.getDefault()).format(Date())
    }
}
