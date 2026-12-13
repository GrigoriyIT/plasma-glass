package local.glassvpn

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PortableTest {
    private val fixture = """
        {
          "format": "glassvpn-encrypted-config",
          "version": 1,
          "kdf": "PBKDF2-HMAC-SHA256",
          "iterations": 600000,
          "salt": "AAECAwQFBgcICQoLDA0ODw==",
          "cipher": "AES-256-GCM",
          "nonce": "AAECAwQFBgcICQoL",
          "tag": "UFD4rGauCmlkxezsAhSNWg==",
          "data": "s12j2D0J4oXcSeNgmw/WPEKdgqXJvllC9kz535jaRDqyPvInNdYJyo+8KXkr2DmrLq4+Zj5zGm+q4gcjOxRv7Np18Ae9VbRu/+oasPG4eMgOzbJe2FfHChJkym+UNfsR9wOTS/43jDHFeoSvmhmmy6M8ihx0MOPigA8CoVfU0biLnLF8GzIzVZNZi5Oa4vaYyEp5H06ER9lzU6VZJV8XgDHlGPCY3zOyxB96uGpBOBEvAqO2riUxU9P7gYkY1kvQcP2hZWxgwifJ+Z6BEkb87iLJUoMsB33cKXWKd3e8gkABdBlau4EHT5dY8Fp0HquqZyG8ZA5f6rZTwgwdp6HRwLMik4ePl67bJMTuxp/jEGdbjGo8azIp0ggR08RSrjLX5ldEk42Q4gh6fdSloHa3xJlilP+FBGXSo0oI8X7XiIXGpLcknjPU3H+Mg04GNZvfat0tnQM60rFLxOc0fV1PCMSyBe0lq8daLSx1Se/RWIwaLvnGwymkVGWOqUP8xYg3YMvKkihqJWSHzP5M5Z1YvdUS7YSq3dzNXg3eUJvzaLLToynutBH5gdMlQBhOPP4QTx0HTdPxiaU+hBdNXsGCnjmfvYzpLjlRrZdp1RDVsjl10KUukW+qMjOVY9qycxkGLtn9dvR2EQAKLa7YIoW5LnUerYaPol2t7KJNZL9WD4UTuXiov/Ooz94yU/6Q3I4e/5CASEVwZ7QMUb2+XlNf+b9Gm2xmMfVpJ2lpfMjyMrwcGfQ6X4g4/wsnH3qmASnIGlamamVmItmr+ao="
        }
    """.trimIndent()

    @Test fun readsPythonFixtureAndRoundTrips() {
        val (settings, servers) = openPortable(fixture.toByteArray(), "test-password")
        assertEquals("test-server", settings.selected)
        assertEquals(listOf("claude.ai", "ChatGPT.app"), settings.vpnOnly)
        assertEquals("vpn.example.com", servers.single().host)
        assertEquals("public-key", servers.single().pbk)
        val sealed = sealPortable(settings, servers, "test-password", ByteArray(16) { it.toByte() },
            ByteArray(12) { it.toByte() })
        val (settings2, servers2) = openPortable(sealed, "test-password")
        assertEquals(settings, settings2)
        assertEquals(servers, servers2)
    }

    @Test fun rejectsWrongPasswordAndTampering() {
        assertThrows(PortableException::class.java) { openPortable(fixture.toByteArray(), "wrong-password") }
        val changed = JSONObject(fixture)
        changed.put("tag", "AAAAAAAAAAAAAAAAAAAAAA==")
        assertThrows(PortableException::class.java) {
            openPortable(changed.toString().toByteArray(), "test-password")
        }
    }

    @Test fun encryptedFileHasNoPlaintextSecrets() {
        val raw = fixture
        assertFalse(raw.contains("vpn.example.com"))
        assertFalse(raw.contains("public-key"))
        assertTrue(raw.contains("AES-256-GCM"))
    }
}
