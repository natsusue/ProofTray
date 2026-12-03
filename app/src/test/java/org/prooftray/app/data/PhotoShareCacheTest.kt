package org.prooftray.app.data

import java.io.File
import java.util.UUID
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PhotoShareCacheTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun sweepRemovesOnlyExpiredUnprotectedShareBatches() {
        val now = System.currentTimeMillis()
        fun batch(age: Long, name: String = UUID.randomUUID().toString()): File {
            val dir = temp.newFolder(name)
            File(dir, "image.jpg").writeText("cache")
            assertTrue(dir.setLastModified(now - age))
            return dir
        }
        val old = PhotoShareCache.graceMillis + 5_000
        val expired = batch(old)
        val pinned = batch(old)
        val fresh = batch(0)
        val unrelated = batch(old, "unrelated")
        PhotoShareCache.expireBatches(temp.root, now, setOf(pinned))
        assertFalse(expired.exists())
        for (kept in listOf(pinned, fresh, unrelated)) assertTrue(File(kept, "image.jpg").isFile)
    }
}
