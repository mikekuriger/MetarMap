package com.airportweather.map.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

class DatabaseSyncUtilsTest {

    @Test
    fun verifiedDownloadReplacesInstalledDatabase() {
        withTempDirectory { directory ->
            val installed = File(directory, "airports.db").apply { writeText("old database") }
            val downloaded = File(directory, "airports.db.tmp").apply { writeText("new database") }

            val installedSuccessfully = DatabaseSyncUtils.installVerifiedDatabase(
                downloaded,
                installed,
                sha256("new database")
            ) { source, destination ->
                Files.move(
                    source.toPath(),
                    destination.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING
                )
            }

            assertTrue(installedSuccessfully)
            assertEquals("new database", installed.readText())
            assertFalse(downloaded.exists())
        }
    }

    @Test
    fun invalidDownloadLeavesInstalledDatabaseUntouched() {
        withTempDirectory { directory ->
            val installed = File(directory, "airports.db").apply { writeText("old database") }
            val downloaded = File(directory, "airports.db.tmp").apply { writeText("invalid database") }

            val installedSuccessfully = DatabaseSyncUtils.installVerifiedDatabase(
                downloaded,
                installed,
                sha256("expected database")
            ) { _, _ ->
                throw AssertionError("Invalid download must not replace the installed database")
            }

            assertFalse(installedSuccessfully)
            assertEquals("old database", installed.readText())
            assertTrue(downloaded.exists())
        }
    }

    private fun sha256(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray())
            .joinToString("") { "%02x".format(it) }

    private inline fun withTempDirectory(block: (File) -> Unit) {
        val directory = Files.createTempDirectory("database-sync-test").toFile()
        try {
            block(directory)
        } finally {
            directory.deleteRecursively()
        }
    }
}
