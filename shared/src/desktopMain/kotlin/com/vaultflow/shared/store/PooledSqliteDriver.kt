package com.vaultflow.shared.store

import app.cash.sqldelight.Query
import app.cash.sqldelight.driver.jdbc.ConnectionManager
import app.cash.sqldelight.driver.jdbc.JdbcDriver
import java.sql.Connection
import java.sql.DriverManager
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.atomic.AtomicInteger

/**
 * File-backed SQLite/SQLCipher driver that REUSES idle JDBC connections.
 *
 * Why: SQLDelight's `JdbcSqliteDriver` picks `ThreadedConnectionManager` for file URLs, which opens a
 * brand-new JDBC connection for every statement run outside a transaction and closes it afterwards.
 * With SQLCipher (`legacy=4`, PBKDF2 key derivation on every open) that costs ~90 ms per statement,
 * so every Desk screen refresh paid it many times over.
 *
 * Semantics kept identical to `ThreadedConnectionManager` + `JdbcSqliteDriverConnectionManager`:
 * - transactions are per thread (`ThreadLocal`), use `BEGIN IMMEDIATE/END/ROLLBACK TRANSACTION`, nest by reusing
 *   the enclosing transaction's connection;
 * - concurrent callers never share a connection at the same time (each borrows its own), so locking and
 *   isolation between threads are unchanged.
 * The only difference: when a connection is released outside a transaction it goes back to a small idle
 * pool (≤ [maxIdle]) instead of being closed. Connections are never handed to two borrowers at once.
 */
internal class PooledSqliteDriver(
    private val url: String,
    private val properties: Properties = Properties(),
    private val maxIdle: Int = 4,
) : JdbcDriver() {

    private val idle = ConcurrentLinkedDeque<Connection>()
    private val open = ConcurrentHashMap.newKeySet<Connection>()
    private val transactions = ThreadLocal<ConnectionManager.Transaction?>()
    private val listeners = LinkedHashMap<String, MutableSet<Query.Listener>>()
    private val opened = AtomicInteger(0)

    @Volatile
    private var closed = false

    private companion object {
        const val BUSY_TIMEOUT_MS = 15_000
    }

    /** Number of physical JDBC connections opened so far (for tests / diagnostics). */
    val physicalOpens: Int get() = opened.get()

    override fun getConnection(): Connection {
        check(!closed) { "driver is closed" }
        while (true) {
            val c = idle.pollFirst() ?: break
            if (!c.isClosed) return c
            open.remove(c)
        }
        val c = DriverManager.getConnection(url, properties)
        // Wait for a competing writer instead of failing at once (applies to BEGIN IMMEDIATE and to commits).
        c.createStatement().use { it.execute("PRAGMA busy_timeout = $BUSY_TIMEOUT_MS") }
        opened.incrementAndGet()
        open.add(c)
        return c
    }

    override fun closeConnection(connection: Connection) {
        // Still the current transaction's connection on this thread: keep it borrowed.
        if (transactions.get()?.connection === connection) return
        if (closed || connection.isClosed || idle.size >= maxIdle) {
            open.remove(connection)
            if (!connection.isClosed) connection.close()
            return
        }
        idle.offerFirst(connection)
    }

    override var transaction: ConnectionManager.Transaction?
        get() = transactions.get()
        set(value) {
            val previous = transactions.get()
            transactions.set(value)
            // Outermost transaction finished: release its connection (back to the pool).
            if (value == null && previous != null) closeConnection(previous.connection)
        }

    /**
     * IMMEDIATE, not DEFERRED: a deferred transaction that reads and then writes while another connection
     * does the same deadlocks, and SQLite answers with SQLITE_BUSY at once without consulting busy_timeout.
     * IMMEDIATE takes the write lock up front, so a second writer simply waits (busy_timeout) and then runs.
     */
    override fun Connection.beginTransaction() {
        prepareStatement("BEGIN IMMEDIATE TRANSACTION").use { it.execute() }
    }

    override fun Connection.endTransaction() {
        prepareStatement("END TRANSACTION").use { it.execute() }
    }

    override fun Connection.rollbackTransaction() {
        prepareStatement("ROLLBACK TRANSACTION").use { it.execute() }
    }

    override fun addListener(vararg queryKeys: String, listener: Query.Listener) {
        synchronized(listeners) {
            queryKeys.forEach { listeners.getOrPut(it) { linkedSetOf() }.add(listener) }
        }
    }

    override fun removeListener(vararg queryKeys: String, listener: Query.Listener) {
        synchronized(listeners) {
            queryKeys.forEach { listeners[it]?.remove(listener) }
        }
    }

    override fun notifyListeners(vararg queryKeys: String) {
        val toNotify = linkedSetOf<Query.Listener>()
        synchronized(listeners) {
            queryKeys.forEach { listeners[it]?.let(toNotify::addAll) }
        }
        toNotify.forEach(Query.Listener::queryResultsChanged)
    }

    override fun close() {
        closed = true
        idle.clear()
        open.forEach { runCatching { it.close() } }
        open.clear()
    }
}
