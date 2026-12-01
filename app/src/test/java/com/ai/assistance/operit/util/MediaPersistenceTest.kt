package com.ai.assistance.operit.util

import com.ai.assistance.operit.api.chat.llmprovider.MediaLinkParser
import com.ai.assistance.operit.api.chat.llmprovider.MediaLinkTag
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito

class MediaPersistenceTest {
    private lateinit var root: File
    private lateinit var logger: org.mockito.MockedStatic<AppLogger>
    private var logging = true
    private var imageLimit = 20
    private var mediaLimit = 12

    @Before fun setup() {
        logger = Mockito.mockStatic(AppLogger::class.java)
        logging = AppLogger.enableFileLogging
        AppLogger.enableFileLogging = false
        root = Files.createTempDirectory("persistent-chat-media").toFile()
        imageLimit = ImagePoolManager.maxPoolSize
        mediaLimit = MediaPoolManager.maxPoolSize
        ImagePoolManager.maxPoolSize = 2
        MediaPoolManager.maxPoolSize = 2
    }

    @After fun cleanup() {
        ImagePoolManager.maxPoolSize = imageLimit
        MediaPoolManager.maxPoolSize = mediaLimit
        root.deleteRecursively()
        AppLogger.enableFileLogging = logging
        logger.close()
    }

    @Test fun `startup and memory eviction retain exact image payloads`() {
        val dir = File(root, "image_pool").apply { mkdirs() }
        repeat(5) { index ->
            File(dir, "image-$index.dat").writeText("payload-$index")
            File(dir, "image-$index.meta").writeText("""{"mimeType":"image/png","width":1,"height":1}""")
        }
        ImagePoolManager.initialize(root)
        assertEquals(2, ImagePoolManager.size())
        repeat(5) { assertEquals("payload-$it", ImagePoolManager.getImage("image-$it")?.base64) }
        assertEquals(10, dir.listFiles()!!.size)
        // Switch away and back to discard the process-local map, like a fresh startup.
        ImagePoolManager.initialize(File(root, "other"), preloadNow = false)
        ImagePoolManager.initialize(root, preloadNow = false)
        assertEquals("payload-0", ImagePoolManager.resolveImage("image-0")?.base64)
    }

    @Test fun `audio and video survive memory eviction and reinitialization`() {
        val dir = File(root, "media_pool").apply { mkdirs() }
        repeat(5) { index ->
            File(dir, "media-$index.b64").writeText("payload-$index")
            File(dir, "media-$index.meta").writeText("video/mp4")
        }
        MediaPoolManager.initialize(root)
        repeat(5) { assertEquals("payload-$it", MediaPoolManager.getMedia("media-$it")?.base64) }
        assertEquals(10, dir.listFiles()!!.size)
        MediaPoolManager.initialize(File(root, "other"), preloadNow = false)
        MediaPoolManager.initialize(root, preloadNow = false)
        assertEquals("payload-0", MediaPoolManager.getMedia("media-0")?.base64)
    }

    @Test fun `raw backups include durable chat media`() {
        assertFalse("image_pool" in OperitPaths.rawSnapshotExcludedFilesTopLevelDirNames())
        assertFalse("media_pool" in OperitPaths.rawSnapshotExcludedFilesTopLevelDirNames())
    }

    @Test fun `media byte budget evicts large clips and skips caching an oversize clip`() {
        MediaPoolManager.initialize(root, preloadNow = false)
        val dir = OperitPaths.mediaPoolDir(root)
        val mib = 1024 * 1024
        val chunk = ByteArray(mib) { 'A'.code.toByte() }
        fun readClip(id: String, sizeMiB: Int): File {
            val file = File(dir, "$id.b64")
            file.outputStream().buffered().use { out -> repeat(sizeMiB) { out.write(chunk) } }
            File(dir, "$id.meta").writeText("video/mp4")
            assertEquals(sizeMiB * mib, MediaPoolManager.getMedia(id)?.base64?.length)
            return file
        }
        val oldest = readClip("first", 9)
        readClip("second", 9)
        oldest.writeText("updated")
        assertEquals("updated", MediaPoolManager.getMedia("first")?.base64)
        val large = readClip("large", 17)
        large.writeText("disk-only")
        assertEquals("disk-only", MediaPoolManager.getMedia("large")?.base64)
    }

    @Test fun `provider reuses the normalized pool string without Android base64 conversion`() {
        MediaPoolManager.initialize(root, preloadNow = false)
        val dir = OperitPaths.mediaPoolDir(root)
        File(dir, "clip.b64").writeText("Y2xpcA==")
        File(dir, "clip.meta").writeText("audio/mpeg")
        val data = requireNotNull(MediaPoolManager.getMedia("clip"))
        val link = requireNotNull(MediaLinkParser.resolveMediaLink(MediaLinkTag("audio", "clip")))
        assertSame(data.base64, link.base64Data)
        assertEquals(4, MediaBase64Limiter.estimateDecodedSizeBytes(link.base64Data, noWrap = true))
    }

    @Test fun `media registration fails when the payload cannot be saved`() {
        MediaPoolManager.initialize(root, preloadNow = false)
        val dir = OperitPaths.mediaPoolDir(root)
        check(dir.delete())
        dir.writeText("not a directory")
        val source = File(root, "recording.wav").apply { writeText("clip") }
        Mockito.mockStatic(android.util.Base64::class.java) { call ->
            java.util.Base64.getEncoder().encodeToString(call.getArgument<ByteArray>(0))
        }.use {
            assertEquals("error", MediaPoolManager.addMedia(source.path, "audio/wav"))
        }
    }

    @Test fun `concurrent registrations of the same file encode outside the pool lock and persist complete entries`() {
        MediaPoolManager.initialize(root, preloadNow = false)
        val source = File(root, "recording.wav").apply { writeText("clip") }
        val encoding = CyclicBarrier(2)
        val workers = Executors.newFixedThreadPool(2)
        try {
            val pending = List(2) {
                workers.submit<String> {
                    Mockito.mockStatic(AppLogger::class.java).use {
                        Mockito.mockStatic(android.util.Base64::class.java) { call ->
                            check(call.method.name == "encodeToString")
                            encoding.await(5, TimeUnit.SECONDS)
                            java.util.Base64.getEncoder().encodeToString(call.getArgument<ByteArray>(0))
                        }.use { MediaPoolManager.addMedia(source.path, "audio/wav") }
                    }
                }
            }
            val ids = pending.map { it.get(10, TimeUnit.SECONDS) }
            assertEquals(2, ids.distinct().size)
            assertFalse("error" in ids)
            MediaPoolManager.initialize(File(root, "other"), preloadNow = false)
            MediaPoolManager.initialize(root, preloadNow = false)
            ids.forEach { assertEquals(MediaPoolManager.MediaData("Y2xpcA==", "audio/wav"), MediaPoolManager.getMedia(it)) }
        } finally {
            workers.shutdownNow()
        }
    }
}
