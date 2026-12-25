package com.vaultflow.shared

import com.vaultflow.shared.capture.CaptureHandler
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.store.DesktopDbFactory
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlinx.coroutines.Dispatchers
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class DeskPersistenceTest {
    @Test
    fun persistentDeskDbSurvivesRestartAndContinuesSeq() = runBlockingTest {
        val tmpDir = Files.createTempDirectory("vf-desk-persist").toFile()
        try {
            val dbName = "vaultflow.db"
            val nodeFile = File(tmpDir, "node_id.txt")
            nodeFile.writeText("n_desktest1")
            val factory = DesktopDbFactory(baseDir = tmpDir)

            // Session 1
            val driver1 = factory.createDriver(dbName)
            val db1 = VaultFlowDatabase(driver1)
            val store1 = EventStore(db1, node = nodeFile.readText().trim(), clockNowMs = { 1_766_565_000_000L }, ioDispatcher = Dispatchers.IO)
            val h1 = CaptureHandler(store1, clockNowMs = { 1_766_565_000_000L })
            val r1 = h1.capture("Draft outline tomorrow", source = "desk", caps = listOf(CapSource.USER))
            driver1.close()

            // Session 2 (restart)
            val driver2 = factory.createDriver(dbName)
            val db2 = VaultFlowDatabase(driver2)
            val store2 = EventStore(db2, node = nodeFile.readText().trim(), clockNowMs = { 1_766_565_010_000L }, ioDispatcher = Dispatchers.IO)
            val h2 = CaptureHandler(store2, clockNowMs = { 1_766_565_010_000L })
            h2.capture("Review draft", source = "desk", caps = listOf(CapSource.USER))

            val item1 = assertNotNull(db2.vaultFlowQueries.selectItemById(r1.itemId.value).executeAsOneOrNull())
            assertEquals("Draft outline", item1.title)

            val seqs = store2.readAllRawEvents().map { it.seq }.sorted()
            assertEquals(listOf(0L, 1L, 2L, 3L), seqs)
            driver2.close()
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
