package com.example

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class CoolantTempParserTest {

    private val manager = ObdBluetoothManager()

    @Test
    fun parseCoolantTemp_validSpacedResponse_returnsExpectedCelsius() {
        val result = manager.parseCoolantTemp("62 11 39 65")
        assertNotNull(result)
        assertEquals(94.444, result!!, 0.01)
    }

    @Test
    fun parseCoolantTemp_validCompactResponse_returnsExpectedCelsius() {
        val result = manager.parseCoolantTemp("62113965")
        assertNotNull(result)
        assertEquals(94.444, result!!, 0.01)
    }

    @Test
    fun parseCoolantTemp_validLowercaseWithNewlines_returnsExpectedCelsius() {
        val result = manager.parseCoolantTemp("62 11 39 65\r\n")
        assertNotNull(result)
        assertEquals(94.444, result!!, 0.01)
    }

    @Test
    fun parseCoolantTemp_rejectsErrorResponses() {
        assertNull(manager.parseCoolantTemp(""))
        assertNull(manager.parseCoolantTemp("   "))
        assertNull(manager.parseCoolantTemp("NO DATA"))
        assertNull(manager.parseCoolantTemp("?"))
        assertNull(manager.parseCoolantTemp("7F 22 31"))
        assertNull(manager.parseCoolantTemp("62 11 39 7F"))
    }

    @Test
    fun parseCoolantTemp_rejectsMissingHeaderOrInvalidHexByte() {
        assertNull(manager.parseCoolantTemp("65"))
        assertNull(manager.parseCoolantTemp("62 11 39"))
        assertNull(manager.parseCoolantTemp("62 11 39 6"))
        assertNull(manager.parseCoolantTemp("62 11 39 650"))
        assertNull(manager.parseCoolantTemp("62 11 39 ZZ"))
        assertNull(manager.parseCoolantTemp("62 11 39 6 5"))
    }
}
