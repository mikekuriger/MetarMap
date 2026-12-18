package com.airportweather.map

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketException
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicReference

class GeoJsonRepositoryTest {
    private lateinit var filesDir: File
    private lateinit var serverSocket: ServerSocket
    private lateinit var serverThread: Thread
    private lateinit var responseBody: AtomicReference<String>

    @Before
    fun setUp() {
        filesDir = Files.createTempDirectory("geojson-repository-test").toFile()
        responseBody = AtomicReference(featureCollection())
        serverSocket = ServerSocket(0, 0, InetSocketAddress("127.0.0.1", 0).address)
        serverThread = Thread {
            while (!serverSocket.isClosed) {
                try {
                    serverSocket.accept().use { socket ->
                        val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
                        while (!reader.readLine().isNullOrEmpty()) {
                            // Consume request headers before writing the response.
                        }
                        val response = responseBody.get().toByteArray(Charsets.UTF_8)
                        val headers = "HTTP/1.1 200 OK\r\n" +
                            "Content-Type: application/json\r\n" +
                            "Content-Length: ${response.size}\r\n" +
                            "Connection: close\r\n\r\n"
                        socket.getOutputStream().use { output ->
                            output.write(headers.toByteArray(Charsets.UTF_8))
                            output.write(response)
                            output.flush()
                        }
                    }
                } catch (e: SocketException) {
                    if (!serverSocket.isClosed) throw e
                }
            }
        }.apply { start() }
    }

    @After
    fun tearDown() {
        serverSocket.close()
        serverThread.join(1_000)
        filesDir.deleteRecursively()
    }

    @Test
    fun tfrSkipsMalformedMiddleFeatureAndKeepsLaterFeature() = runBlocking {
        responseBody.set(featureCollection(tfrFeature("first"), malformedFeature(), tfrFeature("last")))
        val repository = TfrRepository(filesDir, sourceUrl())

        assertTrue(repository.refresh())
        assertEquals(listOf("first", "last"), repository.tfrs.value.map { it.properties.description })
    }

    @Test
    fun suaSkipsMalformedMiddleFeatureAndKeepsLaterFeature() = runBlocking {
        responseBody.set(featureCollection(suaFeature("first"), malformedFeature(), suaFeature("last")))
        val repository = SuaRepository(filesDir, maxAgeMillis = 0, sourceUrl = sourceUrl())

        assertTrue(repository.refresh())
        assertEquals(listOf("first", "last"), repository.sua.value.map { it.properties.name })
    }

    @Test
    fun invalidTfrDownloadsPreserveStateAndCache() = runBlocking {
        responseBody.set(featureCollection(tfrFeature("cached")))
        val repository = TfrRepository(filesDir, sourceUrl())
        assertTrue(repository.refresh())

        val cacheFile = File(filesDir, "geojson/tfrs.geojson")
        val cachedText = cacheFile.readText()
        val currentState = repository.tfrs.value

        listOf(
            """{"type":"FeatureCollection","features":[""",
            """{"type":"Feature","features":[]}""",
        ).forEach { invalidPayload ->
            responseBody.set(invalidPayload)
            assertTrue("A valid cache remains a successful fallback", repository.refresh())
            assertEquals(currentState, repository.tfrs.value)
            assertEquals(cachedText, cacheFile.readText())
        }
    }

    @Test
    fun invalidSuaDownloadsPreserveStateAndCache() = runBlocking {
        responseBody.set(featureCollection(suaFeature("cached")))
        val repository = SuaRepository(filesDir, maxAgeMillis = 0, sourceUrl = sourceUrl())
        assertTrue(repository.refresh())

        val cacheFile = File(filesDir, "geojson/sua.geojson")
        val cachedText = cacheFile.readText()
        val currentState = repository.sua.value

        listOf(
            """{"type":"FeatureCollection","features":[""",
            """{"type":"Feature","features":[]}""",
        ).forEach { invalidPayload ->
            responseBody.set(invalidPayload)
            assertTrue("A valid cache remains a successful fallback", repository.refresh())
            assertEquals(currentState, repository.sua.value)
            assertEquals(cachedText, cacheFile.readText())
        }
    }

    @Test
    fun emptyFeatureCollectionsAreAccepted() = runBlocking {
        responseBody.set(featureCollection(tfrFeature("previous")))
        val tfrRepository = TfrRepository(filesDir, sourceUrl())
        val suaRepository = SuaRepository(filesDir, maxAgeMillis = 0, sourceUrl = sourceUrl())

        assertTrue(tfrRepository.refresh())
        assertTrue(suaRepository.refresh())

        responseBody.set(featureCollection())
        assertTrue(tfrRepository.refresh())
        assertTrue(suaRepository.refresh())
        assertTrue(tfrRepository.tfrs.value.isEmpty())
        assertTrue(suaRepository.sua.value.isEmpty())
        assertEquals(featureCollection(), File(filesDir, "geojson/tfrs.geojson").readText())
        assertEquals(featureCollection(), File(filesDir, "geojson/sua.geojson").readText())
    }

    @Test
    fun invalidDownloadWithoutCacheDoesNotPublishOrCreateCache() = runBlocking {
        responseBody.set("""{"type":"FeatureCollection","features":[""")
        val tfrRepository = TfrRepository(filesDir, sourceUrl())
        val suaRepository = SuaRepository(filesDir, maxAgeMillis = 0, sourceUrl = sourceUrl())

        assertFalse(tfrRepository.refresh())
        assertFalse(suaRepository.refresh())
        assertTrue(tfrRepository.tfrs.value.isEmpty())
        assertTrue(suaRepository.sua.value.isEmpty())
        assertFalse(File(filesDir, "geojson/tfrs.geojson").exists())
        assertFalse(File(filesDir, "geojson/sua.geojson").exists())
    }

    private fun sourceUrl(): String = "http://127.0.0.1:${serverSocket.localPort}/geojson"

    private fun featureCollection(vararg features: String): String =
        """{"type":"FeatureCollection","features":[${features.joinToString(",")}]}"""

    private fun tfrFeature(description: String): String =
        """{"type":"Feature","properties":{"description":"$description"},"geometry":{"type":"Polygon","coordinates":[[[0,0],[1,0],[1,1],[0,0]]]}}"""

    private fun suaFeature(name: String): String =
        """{"type":"Feature","properties":{"NAME":"$name"},"geometry":{"type":"Polygon","coordinates":[[[0,0],[1,0],[1,1],[0,0]]]}}"""

    private fun malformedFeature(): String =
        """{"type":"Feature","properties":{},"geometry":{"type":"Polygon","coordinates":[[["invalid",0]]]}}"""
}
