package com.swonal.kiosk.agent

import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.util.PlaintextTestCipher
import com.swonal.kiosk.util.SecretCipher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class AgentCallConfigStoreTest {

    private lateinit var db: SwonalDatabase
    private lateinit var store: AgentCallConfigStore

    private val prefixCipher = object : SecretCipher {
        override fun encrypt(plaintext: String): String = "ENC:$plaintext"
        override fun decrypt(stored: String): String? =
            if (stored.startsWith("ENC:")) stored.removePrefix("ENC:") else stored
    }

    @BeforeEach
    fun setUp() {
        db = SwonalDatabase(":memory:", PlaintextTestCipher)
        store = AgentCallConfigStore(db, prefixCipher)
    }

    @AfterEach
    fun tearDown() {
        db.close()
    }

    @Test
    fun `saves and masks hermes token while encrypting at rest`() = runBlocking {
        val saved = store.saveConfig(
            backend = "hermes",
            hermesBaseUrl = "http://192.168.1.50:8765/",
            hermesToken = "hermes-secret-9876",
            hermesSessionId = "gym-session",
            ttsMode = StoredAgentCallConfig.TTS_MODE_HERMES_AUDIO,
            handsFree = false,
            injectWorkoutContext = true
        )

        assertEquals(AgentBackendType.HERMES, saved.backend)
        assertEquals("http://192.168.1.50:8765", saved.hermesBaseUrl)
        assertTrue(saved.hasToken)
        assertEquals("••••9876", saved.tokenHint)
        assertEquals("gym-session", saved.hermesSessionId)
        assertFalse(saved.handsFree)
        assertTrue(saved.isConfigured)

        val stored = store.loadStored()
        assertNotEquals("hermes-secret-9876", stored.hermesTokenEnc)
        assertEquals("ENC:hermes-secret-9876", stored.hermesTokenEnc)

        val resolved = store.getResolvedConfig()
        assertEquals("hermes-secret-9876", resolved.hermesToken)
    }

    @Test
    fun `rejects loopback, non-http, query, fragment, and public cleartext URLs`() {
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking {
                store.saveConfig(hermesBaseUrl = "http://127.0.0.1:8765")
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking {
                store.saveConfig(hermesBaseUrl = "ftp://192.168.1.50:21")
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking {
                store.saveConfig(hermesBaseUrl = "https://gateway.example.com?region=west")
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking {
                store.saveConfig(hermesBaseUrl = "https://gateway.example.com/#frag")
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking {
                store.saveConfig(hermesBaseUrl = "http://gateway.example.com")
            }
        }
    }

    @Test
    fun `masks short tokens as null and clears stored credential when gateway URL changes`() = runBlocking {
        val shortSaved = store.saveConfig(
            hermesBaseUrl = "https://gateway.example.com/hermes",
            hermesToken = "abcd"
        )
        assertTrue(shortSaved.hasToken)
        assertNull(shortSaved.tokenHint)

        val sameUrlEdit = store.saveConfig(
            hermesBaseUrl = "https://gateway.example.com/hermes/",
            handsFree = false
        )
        assertTrue(sameUrlEdit.hasToken)
        assertFalse(sameUrlEdit.handsFree)

        val changedUrlEdit = store.saveConfig(
            hermesBaseUrl = "https://other.example.com/hermes"
        )
        assertFalse(changedUrlEdit.hasToken)
        assertNull(changedUrlEdit.tokenHint)
        assertEquals("", store.getResolvedConfig().hermesToken)
    }

    @Test
    fun `concurrent partial saves preserve independent fields atomically`() = runBlocking {
        store.saveConfig(
            hermesBaseUrl = "http://192.168.1.50:9119",
            hermesToken = "secret-token-1234",
            handsFree = true,
            injectWorkoutContext = true
        )
        listOf(
            async { store.saveConfig(handsFree = false) },
            async { store.saveConfig(injectWorkoutContext = false) }
        ).awaitAll()

        val pub = store.getPublicConfig()
        assertFalse(pub.handsFree)
        assertFalse(pub.injectWorkoutContext)
        assertTrue(pub.hasToken)
    }
}
