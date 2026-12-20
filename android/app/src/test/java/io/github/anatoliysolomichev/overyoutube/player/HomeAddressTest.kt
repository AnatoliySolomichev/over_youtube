package io.github.anatoliysolomichev.overyoutube.player

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Ключ ПК уходит открытым текстом — только на адреса домашней сети. */
class HomeAddressTest {
    @Test
    fun homeNetworks() {
        assertTrue(isHomeAddress("http://192.168.1.20:8098"))
        assertTrue(isHomeAddress("http://10.0.2.2:18098"))
        assertTrue(isHomeAddress("http://172.16.5.1:8098"))
        assertTrue(isHomeAddress("http://172.31.255.254:8098"))
    }

    @Test
    fun everythingElseIsNot() {
        assertFalse(isHomeAddress("http://172.32.0.1:8098"))
        assertFalse(isHomeAddress("http://8.8.8.8:8098"))
        assertFalse(isHomeAddress("https://192.168.1.20:8098"))
        assertFalse(isHomeAddress("http://over-youtube.example.org:8098"))
        assertFalse(isHomeAddress("http://192.168.0:8098"))
        assertFalse(isHomeAddress("не адрес"))
    }
}
