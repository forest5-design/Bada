/*
 * Copyright 2026 Bada contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.bluehouse.bada.send

import android.content.ContentResolver
import android.content.res.AssetFileDescriptor
import android.net.Uri
import android.system.Os
import android.system.OsConstants
import dev.bluehouse.bada.discovery.medium.RuntimeEnvironmentDetector
import java.io.File
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.channels.Channels
import java.nio.channels.ReadableByteChannel
import java.util.Collections
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import dev.bluehouse.bada.discovery.diagnostics.DiagnosticLog as Log

/**
 * Verifies the true byte length of outbound `content://` share URIs and spools
 * non-regular, size-mismatched, or compatibility-container streams into private
 * cache files before Quick Share announces `FileMetadata.size` / `total_size`.
 *
 * Why `OpenableColumns.SIZE` cannot be trusted blindly:
 *  - HarmonyOS NEXT compatibility containers (DroiTong / EasyAbroad) and OEM
 *    galleries sharing Moving Photos, HEIF-transcoded images, or privacy-redacted
 *    photos frequently report the raw database `_size` (e.g. 3.55 MB including
 *    Motion Photo video trailer or unredacted EXIF) in `OpenableColumns.SIZE`
 *    while `openInputStream(uri)` delivers only the stripped JPEG (e.g. 2.73 MB).
 *  - Quick Share receivers strictly require `PayloadHeader.total_size` and
 *    `LAST_CHUNK` coverage to match the exact byte count delivered on the wire.
 */
internal class OutboundUriStreamResolver(
    private val contentResolver: ContentResolver,
    private val spoolRootDir: File? = null,
    private val isContainerProvider: () -> Boolean = RuntimeEnvironmentDetector::isCompatibilityContainer,
) {
    private val sessionFiles: MutableList<File> = Collections.synchronizedList(ArrayList())
    private val sessionSpooledBytes: AtomicLong = AtomicLong(0L)

    init {
        sweepStaleSpoolFiles(spoolRootDir)
    }

    fun resolve(
        uri: Uri,
        cursorSize: Long,
    ): ResolvedOutboundStream {
        val probe = probeDescriptor(uri)
        val shouldVerify =
            shouldVerifyStreamBytes(
                cursorSize = cursorSize,
                probe = probe,
                isContainer = isContainerProvider(),
                sessionSpooledBytes = sessionSpooledBytes.get(),
            )
        return if (!shouldVerify) {
            ResolvedOutboundStream(
                size = probe.descriptorSize,
                spooled = false,
                openChannel = { openLiveChannel(uri) },
            )
        } else {
            resolveViaStream(uri, cursorSize, probe)
        }
    }

    /** Deletes temporary spool files created during this send session. */
    fun cleanupSession() {
        val snapshot: List<File>
        synchronized(sessionFiles) {
            snapshot = sessionFiles.toList()
            sessionFiles.clear()
        }
        sessionSpooledBytes.set(0L)
        for (file in snapshot) {
            runCatching { file.delete() }
        }
    }

    private fun resolveViaStream(
        uri: Uri,
        cursorSize: Long,
        probe: DescriptorProbe,
    ): ResolvedOutboundStream {
        val estimatedBytes =
            if (probe.descriptorSize > 0L) {
                probe.descriptorSize
            } else {
                cursorSize.coerceAtLeast(0L)
            }
        val spooled =
            spoolRootDir
                ?.takeIf { dir -> canSpoolToDirectory(dir, estimatedBytes) }
                ?.let { dir ->
                    spoolStreamToFile(
                        spoolDir = dir,
                        openStream = { contentResolver.openInputStream(uri) },
                    )
                }
        return if (spooled != null) {
            sessionFiles.add(spooled.file)
            sessionSpooledBytes.addAndGet(spooled.byteCount)
            Log.e(
                TAG,
                "URI stream spooled uri=$uri cursorSize=$cursorSize " +
                    "descriptorSize=${probe.descriptorSize} actualBytes=${spooled.byteCount}",
            )
            ResolvedOutboundStream(
                size = spooled.byteCount,
                spooled = true,
                openChannel = { FileInputStream(spooled.file).channel },
            )
        } else {
            val streamSize = drainStreamSize { contentResolver.openInputStream(uri) }
            val resolvedSize =
                selectFallbackSize(
                    cursorSize = cursorSize,
                    descriptorSize = probe.descriptorSize,
                    streamSize = streamSize,
                )
            Log.e(
                TAG,
                "URI stream measured without spool uri=$uri cursorSize=$cursorSize " +
                    "descriptorSize=${probe.descriptorSize} streamSize=$streamSize resolvedSize=$resolvedSize",
            )
            ResolvedOutboundStream(
                size = resolvedSize,
                spooled = false,
                openChannel = { openLiveChannel(uri) },
            )
        }
    }

    private fun openLiveChannel(uri: Uri): ReadableByteChannel {
        val stream =
            contentResolver.openInputStream(uri)
                ?: error("ContentResolver returned null InputStream for $uri")
        return Channels.newChannel(stream)
    }

    private fun probeDescriptor(uri: Uri): DescriptorProbe =
        runCatching {
            contentResolver
                .openAssetFileDescriptor(uri, READ_MODE)
                ?.use(::inspectAssetDescriptor)
                ?: DescriptorProbe.Unreadable
        }.getOrElse { e ->
            Log.e(TAG, "URI descriptor probe failed uri=$uri: ${e.message}", e)
            DescriptorProbe.Unreadable
        }

    private fun inspectAssetDescriptor(afd: AssetFileDescriptor): DescriptorProbe {
        val pfd = afd.parcelFileDescriptor
        val fd = pfd.fileDescriptor
        val stat = runCatching { Os.fstat(fd) }.getOrNull()
        val isRegular = stat != null && OsConstants.S_ISREG(stat.st_mode)
        val startOffset = afd.startOffset.coerceAtLeast(0L)
        val declaredLength = afd.declaredLength
        val descriptorSize =
            when {
                declaredLength >= 0L -> declaredLength
                isRegular && stat != null && stat.st_size >= startOffset -> stat.st_size - startOffset
                pfd.statSize >= 0L -> pfd.statSize
                else -> -1L
            }
        val boundaryVerified =
            isRegular &&
                descriptorSize >= 0L &&
                verifyRegularFileBoundary(
                    fd = fd,
                    startOffset = startOffset,
                    size = descriptorSize,
                    hasDeclaredCap = declaredLength >= 0L,
                )
        return DescriptorProbe(
            isRegularFile = isRegular,
            descriptorSize = descriptorSize,
            boundaryVerified = boundaryVerified,
        )
    }

    private fun verifyRegularFileBoundary(
        fd: FileDescriptor,
        startOffset: Long,
        size: Long,
        hasDeclaredCap: Boolean,
    ): Boolean =
        runCatching {
            val oneByte = ByteArray(1)
            if (size == 0L) {
                hasDeclaredCap || Os.pread(fd, oneByte, 0, 1, startOffset) == 0
            } else {
                val lastByteReadable = Os.pread(fd, oneByte, 0, 1, startOffset + size - 1L) == 1
                val endsAtDeclaredBoundary =
                    hasDeclaredCap || Os.pread(fd, oneByte, 0, 1, startOffset + size) == 0
                lastByteReadable && endsAtDeclaredBoundary
            }
        }.getOrDefault(false)

    internal data class DescriptorProbe(
        val isRegularFile: Boolean,
        val descriptorSize: Long,
        val boundaryVerified: Boolean,
    ) {
        companion object {
            val Unreadable: DescriptorProbe =
                DescriptorProbe(
                    isRegularFile = false,
                    descriptorSize = -1L,
                    boundaryVerified = false,
                )
        }
    }

    internal data class SpooledFile(
        val file: File,
        val byteCount: Long,
    )

    internal data class ResolvedOutboundStream(
        val size: Long,
        val spooled: Boolean,
        val openChannel: () -> ReadableByteChannel,
    )

    internal companion object {
        private const val TAG: String = "BadaOutbound"
        private const val READ_MODE: String = "r"
        private const val SPOOL_BUFFER_BYTES: Int = 64 * 1024
        private const val STALE_SPOOL_MAX_AGE_MS: Long = 60L * 60L * 1000L
        private const val MIN_FREE_CACHE_HEADROOM_BYTES: Long = 64L * 1024L * 1024L
        internal const val MAX_CONTAINER_EAGER_FILE_BYTES: Long = 128L * 1024L * 1024L
        internal const val MAX_SESSION_EAGER_SPOOL_BYTES: Long = 128L * 1024L * 1024L
        internal const val MAX_HARD_SPOOL_FILE_BYTES: Long = 512L * 1024L * 1024L
        private const val MAX_STREAM_DRAIN_BYTES: Long = 4L * 1024L * 1024L * 1024L

        internal fun shouldVerifyStreamBytes(
            cursorSize: Long,
            probe: DescriptorProbe,
            isContainer: Boolean,
            sessionSpooledBytes: Long,
        ): Boolean {
            val untrustedDescriptor =
                !probe.isRegularFile || probe.descriptorSize < 0L || !probe.boundaryVerified
            val cursorDisagrees = cursorSize > 0L && cursorSize != probe.descriptorSize
            val containerEagerEligible =
                isContainer &&
                    probe.descriptorSize <= MAX_CONTAINER_EAGER_FILE_BYTES &&
                    sessionSpooledBytes + probe.descriptorSize <= MAX_SESSION_EAGER_SPOOL_BYTES
            return untrustedDescriptor || cursorDisagrees || containerEagerEligible
        }

        internal fun selectFallbackSize(
            cursorSize: Long,
            descriptorSize: Long,
            streamSize: Long,
        ): Long =
            when {
                streamSize >= 0L -> streamSize
                descriptorSize >= 0L -> descriptorSize
                cursorSize >= 0L -> cursorSize
                else -> -1L
            }

        internal fun canSpoolToDirectory(
            spoolDir: File,
            estimatedBytes: Long,
        ): Boolean {
            val withinHardCap = estimatedBytes <= MAX_HARD_SPOOL_FILE_BYTES
            val dirReady = withinHardCap && (spoolDir.isDirectory || spoolDir.mkdirs())
            val usableSpace = if (dirReady) spoolDir.usableSpace else -1L
            val hasDiskHeadroom =
                usableSpace == 0L || usableSpace >= estimatedBytes + MIN_FREE_CACHE_HEADROOM_BYTES
            return dirReady && hasDiskHeadroom
        }

        @Suppress("SwallowedException")
        internal fun spoolStreamToFile(
            spoolDir: File,
            maxBytes: Long = MAX_HARD_SPOOL_FILE_BYTES,
            openStream: () -> InputStream?,
        ): SpooledFile? {
            if (!spoolDir.isDirectory && !spoolDir.mkdirs()) return null
            val tempFile = File(spoolDir, "spool_${System.nanoTime()}_${UUID.randomUUID()}.tmp")
            return try {
                val input = openStream()
                if (input == null) {
                    runCatching { tempFile.delete() }
                    null
                } else {
                    val copied = copyBounded(input, tempFile, maxBytes)
                    if (copied != null) {
                        SpooledFile(file = tempFile, byteCount = copied)
                    } else {
                        runCatching { tempFile.delete() }
                        null
                    }
                }
            } catch (_: IOException) {
                runCatching { tempFile.delete() }
                null
            } catch (_: SecurityException) {
                runCatching { tempFile.delete() }
                null
            }
        }

        private fun copyBounded(
            input: InputStream,
            target: File,
            maxBytes: Long,
        ): Long? =
            input.use { source ->
                FileOutputStream(target).use { out ->
                    copyStreamBounded(source, out, maxBytes)
                }
            }

        private fun copyStreamBounded(
            source: InputStream,
            out: FileOutputStream,
            maxBytes: Long,
        ): Long? {
            val buffer = ByteArray(SPOOL_BUFFER_BYTES)
            var total = 0L
            var exceededCap = false
            var reachedEof = false
            while (!reachedEof && !exceededCap) {
                val read = source.read(buffer)
                when {
                    read < 0 -> reachedEof = true
                    read > 0 && total + read.toLong() > maxBytes -> exceededCap = true
                    read > 0 -> {
                        total += read.toLong()
                        out.write(buffer, 0, read)
                    }
                }
            }
            return if (exceededCap) null else total
        }

        internal fun drainStreamSize(openStream: () -> InputStream?): Long =
            runCatching {
                openStream()?.use { input ->
                    val scratch = ByteArray(SPOOL_BUFFER_BYTES)
                    var total = 0L
                    var reachedEof = false
                    while (!reachedEof && total < MAX_STREAM_DRAIN_BYTES) {
                        val read = input.read(scratch)
                        if (read < 0) {
                            reachedEof = true
                        } else if (read > 0) {
                            total += read.toLong()
                        }
                    }
                    total
                } ?: -1L
            }.getOrDefault(-1L)

        internal fun sweepStaleSpoolFiles(
            spoolDir: File?,
            nowMillis: Long = System.currentTimeMillis(),
            maxAgeMillis: Long = STALE_SPOOL_MAX_AGE_MS,
        ) {
            val children = spoolDir?.takeIf { it.isDirectory }?.listFiles() ?: return
            for (child in children) {
                if (child.isFile && nowMillis - child.lastModified() >= maxAgeMillis) {
                    runCatching { child.delete() }
                }
            }
        }
    }
}
