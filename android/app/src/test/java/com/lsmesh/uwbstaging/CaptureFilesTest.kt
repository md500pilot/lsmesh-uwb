package com.lsmesh.uwbstaging

import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class CaptureFilesTest {
    @get:Rule val disk = TemporaryFolder()

    @Test fun streamsBeyondOldLimitAndRecoversAnIncompleteTail() {
        val root = disk.newFolder()
        val finished = CompletableFuture<Pair<CaptureFiles.Snapshot?, Boolean>>()
        val writer = CaptureFiles.create(root) { snapshot, failed -> finished.complete(snapshot to failed) }
        writer.start()
        try {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
            for (index in 1..125_000) {
                val row = CaptureFiles.Row("accelerometer,sensor,$index", if (index % 500 == 0) "$index,ACCEPTED" else null)
                while (!writer.offer(row)) {
                    assertFalse("Writer stopped unexpectedly", finished.isDone)
                    assertTrue("Writer stalled", System.nanoTime() < deadline)
                    Thread.sleep(1)
                }
            }
        } finally {
            writer.finish()
        }
        val (result, failed) = finished.get(20, TimeUnit.SECONDS)
        assertFalse(failed)
        val snapshot = requireNotNull(result)
        assertEquals(125_000, snapshot.rawCount)
        assertEquals(250, snapshot.gpsCount)
        File(snapshot.path, "raw.csv").appendText("partial,row")
        File(snapshot.path, "gps-quality.csv").appendText("partial")
        val recovered = CompletableFuture<CaptureFiles.Snapshot?>()
        CaptureFiles.findLatest(root, File(root, "legacy")) { found, error ->
            if (error) recovered.completeExceptionally(AssertionError("Recovery failed"))
            else recovered.complete(found)
        }
        val restored = requireNotNull(recovered.get(20, TimeUnit.SECONDS))
        assertEquals(125_000, restored.rawCount)
        assertEquals(250, restored.gpsCount)
        val gps = ByteArrayOutputStream()
        restored.copyTo(gps, gps = true)
        assertTrue(gps.toString("UTF-8").endsWith("125000,ACCEPTED\n"))
    }

    @Test fun exportsLegacySnapshotWithoutRewritingIt() {
        val root = disk.newFolder()
        val legacy = File(root, "last-raw-capture")
        val content = "1\n1\n${CaptureFiles.RAW_HEADER}\nlocation,gps,1\n${CaptureFiles.GPS_HEADER}\n1,ACCEPTED\n"
        legacy.writeText(content)
        val ready = CompletableFuture<CaptureFiles.Snapshot?>()
        CaptureFiles.findLatest(File(root, "captures"), legacy) { snapshot, _ -> ready.complete(snapshot) }
        val result = requireNotNull(ready.get(10, TimeUnit.SECONDS))
        val raw = ByteArrayOutputStream()
        result.copyTo(raw, gps = false)
        assertEquals("${CaptureFiles.RAW_HEADER}\nlocation,gps,1\n", raw.toString("UTF-8"))
        assertEquals(content, legacy.readText())
    }
}
