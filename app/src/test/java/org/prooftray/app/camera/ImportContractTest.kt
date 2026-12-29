package org.prooftray.app.camera

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.prooftray.app.domain.DownloadVariant
import org.prooftray.app.domain.MediaFormat

/** Synthetic on-disk fixtures. Do not generate these with the current writer. */
internal fun previousImport(): JSONObject = JSONObject(
    """
    {
      "id":"import-1", "camera":"body:11", "storage":1, "handle":52, "captured":"20261203T100000",
      "status":"RUNNING", "received":32, "output":"content://media/external_primary/images/media/58",
      "variant":"ORIGINAL", "channel":"WIFI",
      "asset":{"id":"remote-1","uri":"prooftray-remote://remote-1","sourceId":"body:11",
        "name":"FRAME.NEF","format":"RAW","sizeBytes":128,"rating":4,"tags":["portrait"],
        "cameraFileKey":"object-key","downloadState":"REMOTE"}
    }
    """.trimIndent()
)

class ImportContractTest {
    @Test fun preCheckpointRecordPreservesSourceAndUserMarks() {
        val task = decodeCameraDownload(previousImport())
        assertEquals("import-1", task.id)
        assertEquals("body:11", task.photo.cameraIdentity)
        assertEquals("object-key", task.photo.asset.cameraFileKey)
        assertEquals(4, task.photo.asset.rating)
        assertEquals(setOf("portrait"), task.photo.asset.tags)
        assertEquals(58L, cameraOutputId(task.outputUri))
    }

    @Test fun publishedCopyRepairsTheCatalogWithoutClaimingTheOriginal() {
        val row = previousImport().put("variant", "CAMERA_JPEG").put("requestedVariant", "CAMERA_JPEG_8MP")
            .put("payloadBytes", 32).put("preparedBytes", 32).put("portableFormat", "JPEG")
            .put("outputStamp", "100/3").put("channel", "BLUETOOTH").put("batchId", "session-1")
        val task = decodeCameraDownload(row)
        assertEquals(DownloadVariant.CAMERA_JPEG_8MP, task.requestedVariant)
        assertEquals(DownloadVariant.CAMERA_JPEG, task.variant)
        assertEquals(MediaFormat.JPEG, task.outputAsset().format)
        assertEquals(task.photo.asset.id, task.outputAsset().companionOfId)
        assertEquals(CameraOutputAction.REPAIR_IMPORT, cameraOutputAction(task, pending = false, size = 32))
        assertEquals(CameraOutputAction.PROTECT, cameraOutputAction(task, pending = false, size = 128))
        assertFalse(task.canClearHistory)
    }

    @Test fun diskCheckpointAndLiveProgressAreDifferentFacts() {
        val row = previousImport().put("outputStamp", "100/3").put("preparedBytes", 0).put("progress", 80)
            .put("sonyVersion", 27).put("volume", "card-a").put("batchId", "batch-1")
        val task = decodeCameraDownload(row)
        assertEquals(32L, task.syncedBytes)
        assertEquals(27, task.photo.catalogVersion)
        assertEquals("card-a", task.photo.volume)
        assertEquals("batch-1", task.batchId)
        assertTrue(task.awaitSource().confirmResume)
    }
}
