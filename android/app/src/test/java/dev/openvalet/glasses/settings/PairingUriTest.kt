package dev.openvalet.glasses.settings

import dev.openvalet.glasses.net.PairingInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PairingUriTest {
    private val token = "Jx3kQ9vB2mN7pL4sT8wY1zA6cE0fH5gK3jR9uV2xD7o"
    private val example = "glasses://pair?v=1&hosts=192.168.1.20,10.0.0.5&port=7717&token=$token&name=nks-mbp"

    @Test fun `parses the PROTOCOL example`() {
        assertEquals(PairingInfo(1, listOf("192.168.1.20", "10.0.0.5"), 7717, token, "nks-mbp"), PairingUri.parse(example))
    }

    @Test fun `build and parse round trip, including encoded names`() {
        val info = PairingInfo(1, listOf("192.168.1.20"), 7717, token, "Nik's MacBook Pro & co")
        assertEquals(info, PairingUri.parse(PairingUri.build(info)))
        val noName = PairingInfo(1, listOf("10.0.0.5", "192.168.1.20"), 7718, token, null)
        assertEquals(noName, PairingUri.parse(PairingUri.build(noName)))
        assertEquals("glasses://pair?v=1&hosts=10.0.0.5,192.168.1.20&port=7718&token=$token", PairingUri.build(noName))
    }

    @Test fun `accepts an encoded comma in hosts`() {
        assertEquals(listOf("a", "b"), PairingUri.parse("glasses://pair?v=1&hosts=a%2Cb&port=1&token=$token")?.hosts)
    }

    @Test fun `rejects malformed or unsafe uris`() {
        listOf(
            "https://pair?v=1&hosts=a&port=7717&token=$token",
            "glasses://other?v=1&hosts=a&port=7717&token=$token",
            "glasses://pair?v=2&hosts=a&port=7717&token=$token",
            "glasses://pair?v=1&port=7717&token=$token",
            "glasses://pair?v=1&hosts=&port=7717&token=$token",
            "glasses://pair?v=1&hosts=a&port=0&token=$token",
            "glasses://pair?v=1&hosts=a&port=70000&token=$token",
            "glasses://pair?v=1&hosts=a&port=7717&token=short",
            "glasses://pair?v=1&hosts=a&port=7717&token=${token}x",
            "glasses://pair?v=1&hosts=a,b,c,d,e,f,g,h,i&port=7717&token=$token",
            "glasses://pair?v=1&hosts=a&port=7717&token=$token&name=${"n".repeat(65)}",
            "glasses://pair?v=1&hosts=evil%2Fpath&port=7717&token=$token",
            "glasses://pair",
            "not a uri at all %%%",
        ).forEach { assertNull(it, PairingUri.parse(it)) }
    }
}
