package com.personal.gpayledger

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.TextUtils
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.io.File
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {

    private lateinit var db: LedgerDatabase

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        db = LedgerDatabase(applicationContext)

        handleIncomingShareIntent(intent)

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 100)
        }
        AccessibilityGuard.ensureEnabled(this)
        KeepAliveService.start(this)

        setContent {
            MaterialTheme(
                colorScheme = lightColorScheme(
                    primary = Color(0xFF1B5E20),
                    secondary = Color(0xFF2E7D32),
                    background = Color(0xFFF6F8F6),
                    surface = Color.White
                )
            ) {
                LedgerScreen(
                    db = db,
                    onImportUris = { uris -> processReceiptUris(uris) }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingShareIntent(intent)
    }

    private fun handleIncomingShareIntent(intent: Intent?) {
        if (intent == null) return
        val uris = mutableListOf<Uri>()

        when (intent.action) {
            Intent.ACTION_SEND -> {
                val uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                }
                if (uri != null) uris.add(uri)
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val list = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
                }
                if (list != null) uris.addAll(list)
            }
        }

        if (uris.isNotEmpty()) {
            // Clear action so rotating the phone doesn't re-process the same share intent
            intent.action = Intent.ACTION_MAIN
            processReceiptUris(uris)
        }
    }

    private fun processReceiptUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        Toast.makeText(
            this,
            if (uris.size == 1) "Reading receipt..." else "Reading ${uris.size} receipts...",
            Toast.LENGTH_SHORT
        ).show()

        var completed = 0
        var savedCount = 0
        var lastEntry: LedgerEntry? = null

        uris.forEach { uri ->
            ReceiptOcrParser.parseFromUri(this, uri) { entry, _ ->
                completed++
                if (entry != null) {
                    val inserted = db.upsertCaptured(entry)
                    if (inserted) savedCount++
                    lastEntry = entry
                    LedgerEvents.notifyDataChanged()
                }
                if (completed == uris.size) {
                    val msg = when {
                        uris.size == 1 && lastEntry != null -> {
                            val e = lastEntry!!
                            val remarkTag = if (e.remark.isNotBlank()) " • ${e.remark}" else ""
                            if (savedCount > 0) "Saved: ${e.payee} (₹${e.amount.toInt()}$remarkTag)"
                            else "Already logged: ${e.payee}"
                        }
                        savedCount > 0 -> "Saved $savedCount of ${uris.size} receipts"
                        else -> "Could not read receipt. Tap the bug icon to inspect OCR log."
                    }
                    Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LedgerScreen(
    db: LedgerDatabase,
    onImportUris: (List<Uri>) -> Unit
) {
    val context = LocalContext.current
    var entries by remember { mutableStateOf(db.getAllEntries()) }
    var searchQuery by remember { mutableStateOf("") }
    var serviceEnabled by remember { mutableStateOf(isAccessibilityServiceEnabled(context)) }
    var healthText by remember { mutableStateOf(ServiceHealth.summary(context)) }
    var batteryExempt by remember { mutableStateOf(isIgnoringBatteryOptimizations(context)) }
    var canWrite by remember { mutableStateOf(AccessibilityGuard.canWrite(context)) }
    var autoOn by remember { mutableStateOf(AccessibilityGuard.autoEnabled(context)) }
    var editingEntry by remember { mutableStateOf<LedgerEntry?>(null) }
    var showAddDialog by remember { mutableStateOf(false) }
    var showDebugDialog by remember { mutableStateOf(false) }
    val debugDump by LedgerEvents.lastDebugDump.collectAsState()

    val imagePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetMultipleContents()
    ) { uris ->
        if (uris.isNotEmpty()) {
            onImportUris(uris)
        }
    }

    LaunchedEffect(Unit) {
        LedgerEvents.dataChanged.collect {
            entries = db.getAllEntries()
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                serviceEnabled = isAccessibilityServiceEnabled(context)
                healthText = ServiceHealth.summary(context)
                batteryExempt = isIgnoringBatteryOptimizations(context)
                canWrite = AccessibilityGuard.canWrite(context)
                autoOn = AccessibilityGuard.autoEnabled(context)
                AccessibilityGuard.ensureEnabled(context)
                KeepAliveService.start(context)
                entries = db.getAllEntries()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val filteredEntries = remember(entries, searchQuery) {
        if (searchQuery.isBlank()) entries
        else {
            val q = searchQuery.trim().lowercase()
            entries.filter {
                it.payee.lowercase().contains(q) ||
                    it.remark.lowercase().contains(q) ||
                    it.category.lowercase().contains(q) ||
                    it.dateDisplay.lowercase().contains(q)
            }
        }
    }

    val totalDebit = remember(filteredEntries) {
        filteredEntries.filter { it.type == "DEBIT" }.sumOf { it.amount }
    }
    val totalCredit = remember(filteredEntries) {
        filteredEntries.filter { it.type == "CREDIT" }.sumOf { it.amount }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("GPay Ledger", fontWeight = FontWeight.Bold) },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    titleContentColor = Color.White,
                    actionIconContentColor = Color.White
                ),
                actions = {
                    IconButton(onClick = { imagePickerLauncher.launch("image/*") }) {
                        Icon(Icons.Default.PhotoLibrary, contentDescription = "Import Receipt Screenshots")
                    }
                    IconButton(onClick = { showDebugDialog = true }) {
                        Icon(Icons.Default.BugReport, contentDescription = "Scanner Debug Log")
                    }
                    IconButton(onClick = { exportCsv(context, db) }) {
                        Icon(Icons.Default.Share, contentDescription = "Export CSV")
                    }
                }
            )
        },
        floatingActionButton = {
            FloatingActionButton(
                onClick = { showAddDialog = true },
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = Color.White
            ) {
                Icon(Icons.Default.Add, contentDescription = "Add Manual Entry")
            }
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .padding(padding)
                .padding(horizontal = 16.dp)
        ) {
            Spacer(Modifier.height(12.dp))

            CaptureHintCard(
                serviceEnabled = serviceEnabled,
                onImportClick = { imagePickerLauncher.launch("image/*") },
                onSettingsClick = {
                    context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }
            )

            Spacer(Modifier.height(8.dp))

            KeepAliveCard(
                serviceEnabled = serviceEnabled,
                batteryExempt = batteryExempt,
                healthText = healthText,
                canWrite = canWrite,
                autoOn = autoOn,
                onAutoChange = {
                    autoOn = it
                    AccessibilityGuard.setAuto(context, it)
                    if (it) AccessibilityGuard.ensureEnabled(context)
                },
                onCopyCommand = {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("adb", AccessibilityGuard.ADB_COMMAND))
                    Toast.makeText(context, "Command copied", Toast.LENGTH_SHORT).show()
                },
                onBatteryClick = { requestBatteryExemption(context) },
                onAppInfoClick = {
                    context.startActivity(
                        Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:${context.packageName}")
                        )
                    )
                }
            )

            Spacer(Modifier.height(12.dp))

            SummaryCard(
                debit = totalDebit,
                credit = totalCredit,
                count = filteredEntries.size
            )

            Spacer(Modifier.height(12.dp))

            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                modifier = Modifier.fillMaxWidth(),
                placeholder = { Text("Search remarks, payee, category...") },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                trailingIcon = {
                    if (searchQuery.isNotEmpty()) {
                        IconButton(onClick = { searchQuery = "" }) {
                            Icon(Icons.Default.Close, contentDescription = "Clear")
                        }
                    }
                },
                singleLine = true,
                shape = RoundedCornerShape(12.dp)
            )

            Spacer(Modifier.height(12.dp))

            if (filteredEntries.isEmpty()) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = if (entries.isEmpty()) {
                            "No transactions yet.\n\nIn Google Pay, open any receipt -> tap Share -> pick GPay Ledger.\nOr tap the gallery icon above to import receipt screenshots."
                        } else {
                            "No entries match \"$searchQuery\""
                        },
                        color = Color.Gray,
                        modifier = Modifier.padding(24.dp)
                    )
                }
            } else {
                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(bottom = 84.dp)
                ) {
                    items(filteredEntries, key = { it.id }) { entry ->
                        LedgerEntryCard(
                            entry = entry,
                            onClick = { editingEntry = entry }
                        )
                    }
                }
            }
        }
    }

    if (showAddDialog) {
        EntryEditorDialog(
            initial = null,
            onDismiss = { showAddDialog = false },
            onSave = { newEntry ->
                db.upsertCaptured(newEntry)
                entries = db.getAllEntries()
                showAddDialog = false
            },
            onDelete = null
        )
    }

    editingEntry?.let { current ->
        EntryEditorDialog(
            initial = current,
            onDismiss = { editingEntry = null },
            onSave = { updated ->
                db.updateEntry(updated)
                entries = db.getAllEntries()
                editingEntry = null
            },
            onDelete = {
                db.deleteEntry(current.id)
                entries = db.getAllEntries()
                editingEntry = null
            }
        )
    }

    if (showDebugDialog) {
        AlertDialog(
            onDismissRequest = { showDebugDialog = false },
            title = { Text("Scanner & OCR Debug Log") },
            text = {
                Column(
                    modifier = Modifier
                        .heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState())
                ) {
                    Text(
                        text = debugDump,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showDebugDialog = false }) {
                    Text("Close")
                }
            }
        )
    }
}

@Composable
fun CaptureHintCard(
    serviceEnabled: Boolean,
    onImportClick: () -> Unit,
    onSettingsClick: () -> Unit
) {
    val bgColor = Color(0xFFE8F5E9)
    val tintColor = Color(0xFF1B5E20)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(bgColor)
            .clickable { onImportClick() }
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = Icons.Default.DocumentScanner,
            contentDescription = null,
            tint = tintColor
        )
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "Share Receipt or Import Screenshot",
                fontWeight = FontWeight.SemiBold,
                color = tintColor,
                fontSize = 14.sp
            )
            Text(
                text = if (serviceEnabled) "OCR Ready • Accessibility Reader On"
                else "Tap Share in GPay -> GPay Ledger (or tap here to pick screenshots)",
                fontSize = 12.sp,
                color = Color.DarkGray
            )
        }
        IconButton(onClick = onSettingsClick) {
            Icon(
                imageVector = Icons.Default.Settings,
                contentDescription = "Accessibility Settings",
                tint = if (serviceEnabled) tintColor else Color(0xFFE65100)
            )
        }
    }
}

@Composable
fun KeepAliveCard(
    serviceEnabled: Boolean,
    batteryExempt: Boolean,
    healthText: String,
    canWrite: Boolean,
    autoOn: Boolean,
    onAutoChange: (Boolean) -> Unit,
    onCopyCommand: () -> Unit,
    onBatteryClick: () -> Unit,
    onAppInfoClick: () -> Unit
) {
    var expanded by remember { mutableStateOf(!serviceEnabled || !batteryExempt || !canWrite) }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0xFFFFF3E0))
            .padding(12.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { expanded = !expanded },
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = if (serviceEnabled) "Background reader: ON" else "Background reader: OFF (re-enable in Accessibility)",
                modifier = Modifier.weight(1f),
                fontWeight = FontWeight.SemiBold,
                fontSize = 13.sp,
                color = Color(0xFFE65100)
            )
            Text(if (expanded) "Hide" else "Details", fontSize = 12.sp, color = Color.DarkGray)
        }
        if (expanded) {
            Spacer(Modifier.height(6.dp))
            Text(
                if (canWrite) "Self-heal: ACTIVE - the reader is switched back on automatically"
                else "Self-heal: needs a one-time setup",
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (canWrite) Color(0xFF1B5E20) else Color(0xFFB71C1C)
            )
            if (!canWrite) {
                Spacer(Modifier.height(4.dp))
                Text(
                    "Connect the phone to a computer with USB debugging on and run this once:",
                    fontSize = 11.sp,
                    color = Color.DarkGray
                )
                Text(
                    AccessibilityGuard.ADB_COMMAND,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    color = Color.Black
                )
                TextButton(onClick = onCopyCommand) { Text("Copy command") }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "Turn the reader back on automatically",
                    modifier = Modifier.weight(1f),
                    fontSize = 12.sp
                )
                Switch(checked = autoOn, onCheckedChange = onAutoChange)
            }
            Spacer(Modifier.height(4.dp))
            Text(healthText, fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = Color.DarkGray)
            Spacer(Modifier.height(4.dp))
            Text(
                "Tip: lock this app in Recents and don't swipe it away. Updating/reinstalling the APK always turns the accessibility switch off.",
                fontSize = 11.sp,
                color = Color.DarkGray
            )
            Row {
                TextButton(onClick = onBatteryClick, enabled = !batteryExempt) {
                    Text(if (batteryExempt) "Battery: unrestricted" else "Allow unrestricted battery")
                }
                TextButton(onClick = onAppInfoClick) { Text("App info") }
            }
        }
    }
}

@Composable
fun SummaryCard(debit: Double, credit: Double, count: Int) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = Color.White),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column {
                Text("Spent", fontSize = 12.sp, color = Color.Gray)
                Text(
                    formatInr(debit),
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color(0xFFC62828)
                )
            }
            Column(horizontalAlignment = Alignment.End) {
                Text("Received ($count entries)", fontSize = 12.sp, color = Color.Gray)
                Text(
                    formatInr(credit),
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color(0xFF2E7D32)
                )
            }
        }
    }
}

@Composable
fun LedgerEntryCard(entry: LedgerEntry, onClick: () -> Unit) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() },
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = Color.White),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = entry.payee,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 16.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(4.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (entry.remark.isNotBlank()) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(Color(0xFFE8F5E9))
                                .padding(horizontal = 8.dp, vertical = 2.dp)
                        ) {
                            Text(
                                text = entry.remark,
                                fontSize = 12.sp,
                                color = Color(0xFF1B5E20),
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(Color(0xFFEEEEEE))
                            .padding(horizontal = 8.dp, vertical = 2.dp)
                    ) {
                        Text(
                            text = entry.category,
                            fontSize = 11.sp,
                            color = Color.DarkGray
                        )
                    }
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    text = entry.dateDisplay,
                    fontSize = 11.sp,
                    color = Color.Gray
                )
            }
            Spacer(Modifier.width(8.dp))
            Text(
                text = (if (entry.type == "CREDIT") "+" else "-") + formatInr(entry.amount),
                fontWeight = FontWeight.Bold,
                fontSize = 16.sp,
                color = if (entry.type == "CREDIT") Color(0xFF2E7D32) else Color(0xFFC62828)
            )
        }
    }
}

@Composable
fun EntryEditorDialog(
    initial: LedgerEntry?,
    onDismiss: () -> Unit,
    onSave: (LedgerEntry) -> Unit,
    onDelete: (() -> Unit)?
) {
    var payee by remember { mutableStateOf(initial?.payee ?: "") }
    var amountText by remember { mutableStateOf(initial?.amount?.toString() ?: "") }
    var remark by remember { mutableStateOf(initial?.remark ?: "") }
    var category by remember { mutableStateOf(initial?.category ?: "General") }
    var type by remember { mutableStateOf(initial?.type ?: "DEBIT") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) "Add Entry" else "Edit Entry") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = type == "DEBIT",
                        onClick = { type = "DEBIT" },
                        label = { Text("Spent (Debit)") }
                    )
                    FilterChip(
                        selected = type == "CREDIT",
                        onClick = { type = "CREDIT" },
                        label = { Text("Received (Credit)") }
                    )
                }
                OutlinedTextField(
                    value = payee,
                    onValueChange = { payee = it },
                    label = { Text("Payee / Description") },
                    singleLine = true
                )
                OutlinedTextField(
                    value = amountText,
                    onValueChange = { amountText = it },
                    label = { Text("Amount (₹)") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    singleLine = true
                )
                OutlinedTextField(
                    value = remark,
                    onValueChange = {
                        remark = it
                        if (initial == null) category = CategoryGuesser.guess(it, payee)
                    },
                    label = { Text("Remark (e.g., grocery home)") },
                    singleLine = true
                )
                OutlinedTextField(
                    value = category,
                    onValueChange = { category = it },
                    label = { Text("Category") },
                    singleLine = true
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val amount = amountText.toDoubleOrNull() ?: return@TextButton
                    val nowStr = SimpleDateFormat("dd MMM yyyy, h:mm a", Locale.getDefault()).format(Date())
                    val entry = if (initial != null) {
                        initial.copy(
                            payee = payee.ifBlank { "Unknown" },
                            amount = amount,
                            type = type,
                            remark = remark.trim(),
                            category = category.ifBlank { "General" }
                        )
                    } else {
                        LedgerEntry(
                            signature = "manual|${System.currentTimeMillis()}",
                            payee = payee.ifBlank { "Cash Expense" },
                            amount = amount,
                            type = type,
                            remark = remark.trim(),
                            category = category.ifBlank { "General" },
                            dateDisplay = nowStr
                        )
                    }
                    onSave(entry)
                }
            ) {
                Text("Save")
            }
        },
        dismissButton = {
            Row {
                if (onDelete != null) {
                    TextButton(onClick = onDelete) {
                        Text("Delete", color = Color(0xFFC62828))
                    }
                }
                TextButton(onClick = onDismiss) {
                    Text("Cancel")
                }
            }
        }
    )
}

private fun formatInr(amount: Double): String {
    val fmt = NumberFormat.getCurrencyInstance(Locale("en", "IN"))
    return fmt.format(amount)
}

private fun isIgnoringBatteryOptimizations(context: Context): Boolean {
    val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
    return pm.isIgnoringBatteryOptimizations(context.packageName)
}

private fun requestBatteryExemption(context: Context) {
    try {
        context.startActivity(
            Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:${context.packageName}")
            )
        )
    } catch (_: Exception) {
        context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
    }
}

private fun isAccessibilityServiceEnabled(context: Context): Boolean {
    val expected = ComponentName(context, GPayReaderService::class.java).flattenToString()
    val enabledServices = Settings.Secure.getString(
        context.contentResolver,
        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
    ) ?: return false
    val splitter = TextUtils.SimpleStringSplitter(':')
    splitter.setString(enabledServices)
    while (splitter.hasNext()) {
        val component = splitter.next()
        if (component.equals(expected, ignoreCase = true)) return true
    }
    return false
}

private fun exportCsv(context: Context, db: LedgerDatabase) {
    try {
        val csv = db.exportToCsv()
        val exportDir = File(context.cacheDir, "exports").apply { mkdirs() }
        val fileName = "gpay_ledger_${SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date())}.csv"
        val file = File(exportDir, fileName)
        file.writeText(csv)

        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/csv"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "Export Ledger CSV"))
    } catch (e: Exception) {
        Toast.makeText(context, "Export failed: ${e.message}", Toast.LENGTH_LONG).show()
    }
}
