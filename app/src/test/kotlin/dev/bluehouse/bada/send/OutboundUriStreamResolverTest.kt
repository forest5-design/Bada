/*
 * Copyright 2026 Bada contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.bluehouse.bada.send

import dev.bluehouse.bada.send.OutboundUriStreamResolver.DescriptorProbe
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files

class OutboundUriStreamResolverTest {
    @Test
    fun `verifies stream when cursor size disagrees with descriptor size`() {
        val probe =
            DescriptorProbe(
                isRegularFile = true,
                descriptorSize = 2_735_724L,
                boundaryVerified = true,
            )

        assertTrue(
            OutboundUriStreamResolver.shouldVerifyStreamBytes(
                cursorSize = 3_555_527L,
                probe = probe,
                isContainer = false,
                sessionSpooledBytes = 0L,
            ),
        )
    }

    @Test
    fun `verifies stream for pipe or unverified FUSE boundary`() {
        val pipeProbe =
            DescriptorProbe(
                isRegularFile = false,
                descriptorSize = -1L,
                boundaryVerified = false,
            )
        val truncatedFuseProbe =
            DescriptorProbe(
                isRegularFile = true,
                descriptorSize = 3_555_527L,
                boundaryVerified = false,
            )

        assertTrue(
            OutboundUriStreamResolver.shouldVerifyStreamBytes(
                cursorSize = 3_555_527L,
                probe = pipeProbe,
                isContainer = false,
                sessionSpooledBytes = 0L,
            ),
        )
        assertTrue(
            OutboundUriStreamResolver.shouldVerifyStreamBytes(
                cursorSize = 3_555_527L,
                probe = truncatedFuseProbe,
                isContainer = false,
                sessionSpooledBytes = 0L,
            ),
        )
    }

    @Test
    fun `eagerly spools regular files inside container up to session budget`() {
        val probe =
            DescriptorProbe(
                isRegularFile = true,
                descriptorSize = 3_555_527L,
                boundaryVerified = true,
            )

        assertTrue(
            OutboundUriStreamResolver.shouldVerifyStreamBytes(
                cursorSize = 3_555_527L,
                probe = probe,
                isContainer = true,
                sessionSpooledBytes = 0L,
            ),
        )
        assertFalse(
            OutboundUriStreamResolver.shouldVerifyStreamBytes(
                cursorSize = 3_555_527L,
                probe = probe,
                isContainer = true,
                sessionSpooledBytes = OutboundUriStreamResolver.MAX_SESSION_EAGER_SPOOL_BYTES,
            ),
        )
    }

    @Test
    fun `skips stream verification for verified bare-metal regular file with matching cursor size`() {
        val probe =
            DescriptorProbe(
                isRegularFile = true,
                descriptorSize = 10_485_760L,
                boundaryVerified = true,
            )

        assertFalse(
            OutboundUriStreamResolver.shouldVerifyStreamBytes(
                cursorSize = 10_485_760L,
                probe = probe,
                isContainer = false,
                sessionSpooledBytes = 0L,
            ),
        )
    }

    @Test
    fun `spoolStreamToFile captures exact stripped stream bytes and allows repeatable reads`() {
        val spoolDir = Files.createTempDirectory("bada-spool-test").toFile()
        try {
            val strippedPayload = ByteArray(150_000) { index -> (index % 251).toByte() }
            var streamOpens = 0
            val spooled =
                OutboundUriStreamResolver.spoolStreamToFile(spoolDir = spoolDir) {
                    streamOpens++
                    ByteArrayInputStream(strippedPayload)
                }

            assertNotNull(spooled)
            assertEquals(1, streamOpens)
            assertEquals(strippedPayload.size.toLong(), spooled!!.byteCount)
            assertEquals(strippedPayload.size.toLong(), spooled.file.length())

            val firstRead = FileInputStream(spooled.file).use(InputStream::readBytes)
            val secondRead = FileInputStream(spooled.file).use(InputStream::readBytes)
            assertArrayEquals(strippedPayload, firstRead)
            assertArrayEquals(strippedPayload, secondRead)
        } finally {
            spoolDir.deleteRecursively()
        }
    }

    @Test
    fun `spoolStreamToFile deletes partial temp file on cap overflow or IO error`() {
        val spoolDir = Files.createTempDirectory("bada-spool-cap-test").toFile()
        try {
            val oversized =
                OutboundUriStreamResolver.spoolStreamToFile(
                    spoolDir = spoolDir,
                    maxBytes = 1024L,
                ) {
                    ByteArrayInputStream(ByteArray(4096))
                }
            assertNull(oversized)
            assertEquals(0, spoolDir.listFiles()?.size ?: 0)

            val failing =
                OutboundUriStreamResolver.spoolStreamToFile(spoolDir = spoolDir) {
                    object : InputStream() {
                        override fun read(): Int = throw IOException("broken pipe")
                    }
                }
            assertNull(failing)
            assertEquals(0, spoolDir.listFiles()?.size ?: 0)
        } finally {
            spoolDir.deleteRecursively()
        }
    }

    @Test
    fun `sweepStaleSpoolFiles removes expired files and preserves fresh ones`() {
        val spoolDir = Files.createTempDirectory("bada-spool-sweep-test").toFile()
        try {
            val now = 1_800_000_000_000L
            val staleFile = spoolDir.resolve("stale.tmp").apply { writeBytes(byteArrayOf(1, 2)) }
            val freshFile = spoolDir.resolve("fresh.tmp").apply { writeBytes(byteArrayOf(3, 4)) }
            assertTrue(staleFile.setLastModified(now - 7_200_000L))
            assertTrue(freshFile.setLastModified(now - 60_000L))

            OutboundUriStreamResolver.sweepStaleSpoolFiles(
                spoolDir = spoolDir,
                nowMillis = now,
                maxAgeMillis = 3_600_000L,
            )

            assertFalse(staleFile.exists())
            assertTrue(freshFile.exists())
        } finally {
            spoolDir.deleteRecursively()
        }
    }
}
