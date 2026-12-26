package ru.lecturenotes.app.network

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyTransportTest {

    @Test
    fun keysGoOnlyOverHttpsOrWithinTheComputer() {
        listOf("https://api.example.com/", "http://10.0.2.2:8000/", "http://localhost:8000/", "http://127.0.0.1/")
            .forEach { assertTrue(it, KeyTransport.isSafe(it)) }
        listOf("http://192.168.1.10:8000/", "http://api.example.com/", "http://10.0.2.2.evil.example/", "мусор")
            .forEach { assertFalse(it, KeyTransport.isSafe(it)) }
    }
}
