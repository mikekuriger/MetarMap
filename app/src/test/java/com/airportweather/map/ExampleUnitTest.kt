package com.airportweather.map

import org.junit.Test

import org.junit.Assert.*
import java.io.File

/**
 * Example local unit test, which will execute on the development machine (host).
 *
 * See [testing documentation](http://d.android.com/tools/testing).
 */
class ExampleUnitTest {
    @Test
    fun addition_isCorrect() {
        assertEquals(4, 2 + 2)
    }

    @Test
    fun tafClassificationIgnoresScatteredAndFewCloudBases() {
        val forecast = taf(
            visibility = "6+",
            skyCover = listOf("SCT", "FEW"),
            cloudBase = listOf(500, 1000),
        )

        assertEquals("VFR", classify(forecast))
    }

    @Test
    fun tafClassificationUsesLowestActualCeiling() {
        val forecast = taf(
            visibility = "10",
            skyCover = listOf("BKN", "OVC"),
            cloudBase = listOf(2500, 4000),
        )

        assertEquals("MVFR", classify(forecast))
    }

    @Test
    fun tafClassificationUsesWorseOfCeilingAndVisibility() {
        assertEquals(
            "IFR",
            classify(taf("1.5", listOf("BKN"), listOf(5000))),
        )
        assertEquals(
            "LIFR",
            classify(taf("10", listOf("OVC"), listOf(400))),
        )
    }

    @Test
    fun tafClassificationUsesAvailableInputAndReturnsUnknownWhenBothAreMissing() {
        assertEquals(
            "IFR",
            classify(taf(null, listOf("BKN"), listOf(800))),
        )
        assertEquals(
            "MVFR",
            classify(taf("4", listOf("SCT"), listOf(500))),
        )
        assertEquals(
            "Unknown",
            classify(taf("VRB", listOf("SCT"), listOf(500))),
        )
    }

    private fun classify(forecast: TAF): String =
        WeatherRepository(File("")).determineTafConditions(forecast)

    private fun taf(
        visibility: String?,
        skyCover: List<String?>,
        cloudBase: List<Int?>,
    ) = TAF("TEST", visibility, skyCover, cloudBase)
}