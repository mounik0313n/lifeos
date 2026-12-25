package com.vaultflow.desk

import com.vaultflow.shared.connectors.ConnectorService
import com.vaultflow.shared.connectors.RawNotification
import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.export.ExportOptions
import com.vaultflow.shared.export.ExportService
import com.vaultflow.shared.export.ReadableExportBuilder
import com.vaultflow.shared.export.SensitiveClass
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.money.MoneyService
import com.vaultflow.shared.money.PayeeCategorizer
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.DesktopDbFactory
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.VaultFlowDatabase
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

private const val GPAY = "com.google.android.apps.nbu.paisa.user"

/** Seeds synthetic data (items incl. Telugu + CSV-hostile text, one sensitive item, two UPI payments). */
private suspend fun seedSynthetic(db: VaultFlowDatabase, store: EventStore, clock: () -> Long) {
    store.append(
        listOf(
            Command.CreateItem(Id("exp-selftest-1"), ItemSnapshot(kind = "task", title = "పాలు కొనాలి, \"urgent\"", body = "line1\nline2")),
            Command.CreateItem(Id("exp-selftest-2"), ItemSnapshot(kind = "note", title = "Synthetic note")),
            Command.CreateItem(Id("exp-selftest-3"), ItemSnapshot(kind = "note", title = "Synthetic lab result", sensitivity = "health")),
        ),
        Actor.USER,
    )
    val svc = ConnectorService(db, store, clock, connectors = emptyList())
    svc.onNotification(RawNotification(GPAY, "₹250 paid to Demo Cafe", "Paid via UPI", clock(), "exp-k1"))
    svc.onNotification(RawNotification(GPAY, "₹1,200 paid to Demo Store", "Paid via UPI", clock() + 1, "exp-k2"))
}

/**
 * `--selftest --phase export` (temp profile only): synthetic data on the real file DB → ExportService on a
 * separate connection → a temp folder OUTSIDE the profile. Checks CSV row counts, money/health left out by
 * default, no local_* / key files, README present, money included only when ticked. Prints counts only.
 */
internal fun runExportSelfTest(profileDir: File, db: VaultFlowDatabase, nodeId: String): Int = runBlocking {
    val clock = { System.currentTimeMillis() }
    val store = EventStore(db, node = nodeId, clockNowMs = clock, ioDispatcher = Dispatchers.IO)
    seedSynthetic(db, store, clock)
    val dbFile = File(profileDir, DESK_DB_FILE)
    val out = Files.createTempDirectory("vf-export-selftest").toFile()
    try {
        val export = ExportService(openDriver = { DesktopDbFactory().openExisting(dbFile) }, forbiddenRoots = listOf(profileDir))
        val refused = runCatching { export.export(profileDir, ExportOptions(), clock()) }.isFailure
        val r = export.export(out, ExportOptions(), clock())
        val names = r.folder.listFiles().orEmpty().map { it.name }.toSet()
        // Rows are counted by id prefix (a quoted multi-line body spans two physical lines).
        val itemRows = db.vaultFlowQueries.selectActiveItems().executeAsList().count { it.sensitivity !in setOf("health", "money", "intimate") }
        val itemsCsvRows = File(r.folder, "items.csv").readLines(Charsets.UTF_8).count { it.startsWith("exp-selftest-") }
        val noLocal = names.none { it.startsWith("local_") || it.contains("key") || it.contains("secret") } &&
            ReadableExportBuilder.neverExportReason("local_sync_peer_secrets") != null && "local_sync_peer_secrets" in r.report.skipped
        val noMoney = "ledger.csv" !in names && "money_settings.csv" !in names
        val all = File(r.folder, "events.jsonl").readText(Charsets.UTF_8) + File(r.folder, "signals.csv").takeIf { it.exists() }?.readText(Charsets.UTF_8).orEmpty()
        val sensitiveAbsent = !all.contains("Demo Cafe") && !all.contains("Synthetic lab result")
        val readme = "README.txt" in names && File(r.folder, "README.txt").readText(Charsets.UTF_8).contains("NOT encrypted")
        val withMoney = export.export(out, ExportOptions(include = setOf(SensitiveClass.MONEY)), clock())
        val ledgerRows = File(withMoney.folder, "ledger.csv").takeIf { it.exists() }?.readLines(Charsets.UTF_8)?.drop(1)?.count { it.isNotBlank() } ?: -1
        val ledgerCount = db.connectorsQueries.selectAllLedger().executeAsList().size
        val ok = refused && noLocal && noMoney && sensitiveAbsent && readme && itemsCsvRows == itemRows && r.report.files["items.csv"] == itemRows && ledgerRows == ledgerCount && r.report.excludedRows >= 1
        println(
            "DESK_SELFTEST_EXPORT=${if (ok) "PASS" else "FAIL"} files=${names.size} items_rows=$itemsCsvRows items_db=$itemRows " +
                "no_local=$noLocal money_excluded=$noMoney sensitive_text_absent=$sensitiveAbsent readme=$readme " +
                "profile_refused=$refused excluded_rows=${r.report.excludedRows} excluded_events=${r.report.excludedEvents} ledger_rows_when_ticked=$ledgerRows/$ledgerCount",
        )
        if (ok) 0 else 1
    } finally {
        out.deleteRecursively()
    }
}

/**
 * `--selftest --phase money` (temp profile only): synthetic UPI notification → ConnectorService → ledger →
 * MoneyService summary; category correction → payee rule → undo. Prints amounts in paise and counts only.
 */
internal fun runMoneySelfTest(db: VaultFlowDatabase, nodeId: String): Int = runBlocking {
    val clock = { System.currentTimeMillis() }
    val store = EventStore(db, node = nodeId, clockNowMs = clock, ioDispatcher = Dispatchers.IO)
    seedSynthetic(db, store, clock)
    val money = MoneyService(db, store)
    val s = money.summary(clock())
    val cafe = s.recent.firstOrNull { it.amountPaise == 25_000L }
    val guessed = cafe?.category == PayeeCategorizer.FOOD
    val ids = cafe?.let { money.categorize(it.id, PayeeCategorizer.ENTERTAINMENT, applyToPayee = true) }.orEmpty()
    val corrected = cafe?.let { money.entry(it.id)?.category } == PayeeCategorizer.ENTERTAINMENT
    val undone = money.undo(ids) && cafe?.let { money.entry(it.id)?.category } == PayeeCategorizer.FOOD
    val consentOff = money.plannerRows(clock()).isEmpty()
    val ok = s.today.spentPaise >= 145_000L && guessed && ids.size == 2 && corrected && undone && consentOff
    println(
        "DESK_SELFTEST_MONEY=${if (ok) "PASS" else "FAIL"} today_spent_paise=${s.today.spentPaise} debits=${s.today.debits} " +
            "guess_ok=$guessed correction_events=${ids.size} corrected=$corrected undone=$undone planner_rows_without_consent=${!consentOff}",
    )
    if (ok) 0 else 1
}
