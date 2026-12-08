package com.ksyoon.jarvis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException

class AgentWorldTest {
    private val key = "0123456789abcdef0123456789abcdef"

    @Test
    fun splitsAPastedAddressIntoOriginAndKey() {
        val link = Link.parse("  https://Box.Tail1234.ts.net:4780/#k=$key \n")!!
        assertEquals("https://box.tail1234.ts.net:4780", link.origin)
        assertEquals("box.tail1234.ts.net:4780", link.host)
        assertEquals(key, link.key)
        assertEquals(key, Link.parse("https://box.ts.net:4780/?lang=ko&k=$key")!!.key)
        assertEquals("https://box.ts.net", Link.parse("https://box.ts.net:443/#k=$key")!!.origin)
    }

    @Test
    fun refusesPlainHttpAndAddressesWithoutAKey() {
        assertNull(Link.parse("http://box.ts.net:4780/#k=$key"))
        assertNull(Link.parse("https://box.ts.net:4780/"))
        assertNull(Link.parse("https://box.ts.net:4780/#k=short"))
        assertNull(Link.parse("box.ts.net:4780/#k=$key"))
        assertNull(Link.parse("아무 말"))
    }

    @Test
    fun readsSnapshotPatchAndKeepaliveFrames() {
        val stream = "data: {\"at\":1,\"agents\":[]}\n\n: keepalive\n\nevent: patch\ndata: {\"at\":2,\n" +
            "data: \"order\":[\"a\"]}\n\nevent: patch\ndata: {\"at\":3}\n\n"
        val seen = ArrayList<String>()
        AgentWorld.readFrames(stream.reader().buffered()) { kind, frame ->
            seen += "$kind ${frame.optInt("at")}"
            seen.size < 3
        }
        assertEquals(listOf("snapshot 1", "keepalive 0", "patch 2"), seen)
    }

    @Test
    fun aStreamThatClosesIsAnError() {
        assertThrows(IOException::class.java) {
            AgentWorld.readFrames("data: {\"at\":1}\n\n".reader().buffered()) { _, _ -> true }
        }
    }
}
