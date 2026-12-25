package com.vaultflow.shared

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import com.vaultflow.shared.store.DesktopDbFactory
import com.vaultflow.shared.store.PooledSqliteDriver
import com.vaultflow.shared.store.VaultFlowDatabase
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The Desk file driver must reuse connections without changing transaction semantics. */
class PooledSqliteDriverTest {
    private val dir: File = Files.createTempDirectory("vf-pool").toFile()

    @AfterTest
    fun cleanup() {
        dir.deleteRecursively()
    }

    private fun open(): SqlDriver = DesktopDbFactory(dir).createDriver("pool.db")

    private fun count(driver: SqlDriver, table: String): Long = driver.executeQuery(
        null, "SELECT count(*) FROM $table", { c -> QueryResult.Value(if (c.next().value) c.getLong(0) ?: 0L else 0L) }, 0,
    ).value

    @Test
    fun standaloneStatementsReuseOneConnection() {
        val driver = assertIs<PooledSqliteDriver>(open(), "file DBs must use the pooled driver")
        val before = driver.physicalOpens
        repeat(200) { count(driver, "events") }
        val opened = driver.physicalOpens - before
        assertTrue(opened <= 1, "200 standalone reads opened $opened physical connections")
        driver.close()
    }

    @Test
    fun rollbackDiscardsAndNestedTransactionsShareTheConnection() {
        val driver = open()
        val db = VaultFlowDatabase(driver)
        driver.execute(null, "CREATE TABLE t(x INTEGER)", 0)
        assertFails {
            db.transaction {
                driver.execute(null, "INSERT INTO t VALUES (1)", 0)
                db.transaction { driver.execute(null, "INSERT INTO t VALUES (2)", 0) }
                error("boom")
            }
        }
        assertEquals(0L, count(driver, "t"), "rolled-back rows must not survive on a reused connection")
        db.transaction {
            driver.execute(null, "INSERT INTO t VALUES (3)", 0)
            db.transaction { driver.execute(null, "INSERT INTO t VALUES (4)", 0) }
        }
        assertEquals(2L, count(driver, "t"))
        driver.close()
        // Durable across a fresh open.
        val again = open()
        assertEquals(2L, count(again, "t"))
        again.close()
    }

    @Test
    fun concurrentTransactionsOnSeparateThreadsAllCommit() {
        val driver = open()
        val db = VaultFlowDatabase(driver)
        driver.execute(null, "CREATE TABLE c(x INTEGER)", 0)
        val pool = Executors.newFixedThreadPool(4)
        val done = CountDownLatch(4)
        val errors = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
        repeat(4) { w ->
            pool.execute {
                try {
                    repeat(25) { i ->
                        // No retry: concurrent writers must simply wait their turn.
                        db.transaction { driver.execute(null, "INSERT INTO c VALUES (${w * 100 + i})", 0) }
                    }
                } catch (t: Throwable) {
                    errors.add(t)
                } finally {
                    done.countDown()
                }
            }
        }
        assertTrue(done.await(120, TimeUnit.SECONDS))
        pool.shutdown()
        assertTrue(errors.isEmpty(), "errors: ${errors.map { it.message }}")
        assertEquals(100L, count(driver, "c"))
        driver.close()
    }
    @Test
    fun readThenWriteTransactionsOnTwoThreadsDoNotFailWithBusy() {
        // Regression (found by Slice 9b): two DEFERRED transactions that each read and then write deadlock,
        // and SQLite fails one of them with SQLITE_BUSY immediately. IMMEDIATE transactions must both commit.
        val driver = open()
        val db = VaultFlowDatabase(driver)
        driver.execute(null, "CREATE TABLE rw(x INTEGER)", 0)
        val bothRead = CountDownLatch(2)
        val pool = Executors.newFixedThreadPool(2)
        val errors = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
        val done = CountDownLatch(2)
        repeat(2) { w ->
            pool.execute {
                try {
                    db.transaction {
                        count(driver, "rw")
                        bothRead.countDown()
                        bothRead.await(500, TimeUnit.MILLISECONDS) // deferred: both now hold read locks
                        driver.execute(null, "INSERT INTO rw VALUES ($w)", 0)
                    }
                } catch (t: Throwable) {
                    errors.add(t)
                } finally {
                    done.countDown()
                }
            }
        }
        assertTrue(done.await(60, TimeUnit.SECONDS))
        pool.shutdown()
        assertTrue(errors.isEmpty(), "errors: ${errors.map { it.message }}")
        assertEquals(2L, count(driver, "rw"))
        driver.close()
    }
}
