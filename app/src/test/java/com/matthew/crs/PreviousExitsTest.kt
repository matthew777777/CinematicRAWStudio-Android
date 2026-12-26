// SPDX-License-Identifier: GPL-3.0-or-later
package com.matthew.crs

import org.junit.Assert.assertEquals
import org.junit.Test

class PreviousExitsTest {
    @Test fun readableKeepsNamesOfANativeTrace() {
        val bytes = byteArrayOf(0, 1) + "vulkan.adreno.so".toByteArray() + byteArrayOf(10, 5) + "abc".toByteArray() + byteArrayOf(0) + "SIGSEGV".toByteArray()
        assertEquals("vulkan.adreno.so\nSIGSEGV\n", PreviousExits.readable(bytes))
        assertEquals("", PreviousExits.readable(ByteArray(0)))
    }
}
