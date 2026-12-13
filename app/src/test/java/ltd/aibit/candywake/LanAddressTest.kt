package ltd.aibit.candywake

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LanAddressTest {
    @Test fun unsignedAddressesAndInvalidOctets() {
        assertEquals(0L, LanScanner.ipv4ToLong("0.0.0.0"))
        assertEquals(0xffffffffL, LanScanner.ipv4ToLong("255.255.255.255"))
        listOf("1..2.3", "10.0.00.1", "0.0.0.256", "-1.2.3.4", "1.2.3", "1.2.3.4.5")
            .forEach { assertNull(it, LanScanner.ipv4ToLong(it)) }
    }

    @Test fun neighborsSortNumericallyAndExcludeSelfAndOutsideAddresses() {
        val addresses = listOf("10.0.0.10", "10.0.0.1", "10.0.0.2", "10.0.0.255", "10.0.1.1")
        val devices = addresses.map { LanDevice(it, "02:00:00:00:00:01") }
        assertEquals(listOf(devices[2], devices[0]),
            LanScanner.sortedNeighbors(devices, 0x0a000001L, 0x0a000001L..0x0a0000feL))
    }
}
