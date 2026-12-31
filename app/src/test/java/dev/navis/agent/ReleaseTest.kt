package dev.navis.agent

import dev.navis.agent.update.Release
import dev.navis.agent.update.copyVerified
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

class ReleaseTest {
    private val payload = ByteArray(70_100) { (it % 131).toByte() }
    private val digest = MessageDigest.getInstance("SHA-256").digest(payload).toHexString()
    private fun release(version: String, hash: String = digest, length: Long = payload.size.toLong()) =
        Release.parse("""{"version":"$version","size":$length,"sha256":"$hash","url":"https://example.invalid"}""")

    @Test fun comparesNumericVersionsAndDerivesOnlyRepositoryUrls() {
        val next = release("1.10.0")
        assertTrue(next.code > release("1.9.99").code)
        assertEquals(11000, next.code)
        assertEquals("https://github.com/Nyctflora/navis-agent/releases/download/v1.10.0/Navis-1.10.0-arm64-v8a.apk", next.url)
        listOf("1.0", "1.0.0-rc", "../main", "1.100.2", "00.1.2").forEach { version ->
            assertThrows(IllegalArgumentException::class.java) { release(version) }
        }
        assertThrows(IllegalArgumentException::class.java) { release("1.0.0", "xyz") }
        assertThrows(IllegalArgumentException::class.java) { release("1.0.0", length = 80_000_000L) }
    }

    @Test fun usesOnlyTheSignedReleaseAssetFromTheSameProject() {
        val data = """{"tag_name":"v1.1.0","assets":[{"name":"Navis-1.1.0-arm64-v8a.apk",
            "id":124,"size":${payload.size},"digest":"sha256:$digest","url":"https://example.invalid"}]}"""
        val fallback = Release.fromGitHub(data)
        assertEquals(release("1.1.0").sha256, fallback.sha256)
        assertEquals("https://api.github.com/repos/Nyctflora/navis-agent/releases/assets/124", fallback.url)
        assertThrows(IllegalArgumentException::class.java) {
            Release.fromGitHub(data.replace("sha256:", "sha1:"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            Release.fromGitHub(data.replace("124,", "-2,"))
        }
    }

    @Test fun detectsTruncationExtraBytesAndWrongDigest() {
        val artifact = release("1.1.0")
        val output = ByteArrayOutputStream()
        val progress = mutableListOf<Int>()
        copyVerified(payload.inputStream(), output, artifact) { progress.add(it) }
        assertArrayEquals(payload, output.toByteArray())
        assertEquals(100, progress.last())
        for (bad in listOf(payload.copyOf(payload.size - 1), payload + 1.toByte(), payload.reversedArray())) {
            assertThrows(IllegalArgumentException::class.java) {
                copyVerified(bad.inputStream(), ByteArrayOutputStream(), artifact) {}
            }
        }
    }
}
