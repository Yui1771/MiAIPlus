package io.github.miaiplus

import android.app.Application
import android.app.KeyguardManager
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PcPairingTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val first = "ab12".repeat(16)
    private val second = "34cd".repeat(16)
    private val worker = Executors.newSingleThreadExecutor()
    private val connected = AtomicBoolean(true)
    private val lock get() = shadowOf(context.getSystemService(KeyguardManager::class.java))
    private val callbacks = mutableListOf<Runnable>()

    @Before fun prepare() {
        lock.setKeyguardLocked(false)
        PcPairing.load(context)
    }

    @After fun cleanup() {
        connected.set(false)
        worker.shutdownNow()
        assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS))
        callbacks.forEach(PcPairing::detach)
        PcPairing.paired.value.forEach { PcPairing.revoke(context, it) }
        lock.setKeyguardLocked(false)
        assertFalse(PcPairing.isPending())
    }

    private fun connect(id: String, onClosed: Runnable = Runnable {}) =
        PcPairing.authorize(context, id, "", false, connected::get, onClosed.also(callbacks::add))

    private fun request(id: String = first, answer: (PcPairRequest) -> Unit): String {
        val result = worker.submit<String> {
            PcPairing.authorize(context, id, "1234 ABCD 5678", true, connected::get) {}
        }
        val prompt = runBlocking { withTimeout(3000) { PcPairing.pending.filterNotNull().first() } }
        answer(prompt)
        return result.get(3, TimeUnit.SECONDS)
    }

    @Test fun onlyTheCurrentVisiblePromptCanEstablishPersistentTrust() {
        assertEquals("pairing_required", connect(first))
        assertNull(PcPairing.pending.value)
        assertEquals("pairing_denied", request { prompt ->
            assertFalse(PcPairing.respond(context, prompt.copy(), true))
            assertEquals("pairing_busy", PcPairing.authorize(context, second, "", true, connected::get) {})
            assertTrue(PcPairing.respond(context, prompt, false))
            assertFalse(PcPairing.respond(context, prompt, true))
        })
        assertEquals("pairing_required", connect(first))
        assertEquals("", request { assertTrue(PcPairing.respond(context, it, true)) })
        PcBridgeGrant(context).revoke()
        PcPairing.load(context)
        assertEquals(listOf(first), PcPairing.paired.value)
        assertEquals("", connect(first))
        assertEquals("pairing_required", connect(second))
    }

    @Test fun disconnectLockAndDeadlineRetireThePromptWithoutTrustingTheKey() {
        assertEquals("pairing_timeout", request {
            ShadowSystemClock.advanceBy(Duration.ofSeconds(91))
            assertFalse(PcPairing.respond(context, it, true))
        })
        assertEquals("device_locked", request { lock.setKeyguardLocked(true) })
        assertEquals("device_locked", PcPairing.authorize(context, first, "", true, connected::get) {})
        lock.setKeyguardLocked(false)
        assertEquals("pairing_denied", request { connected.set(false) })
        PcPairing.load(context)
        assertTrue(PcPairing.paired.value.isEmpty())
    }

    @Test fun revocationDisconnectsOnlyLiveClientsOfTheSelectedComputer() {
        for (id in listOf(first, second)) {
            assertEquals("", request(id) { assertTrue(PcPairing.respond(context, it, true)) })
        }
        val closed = mutableListOf<String>()
        val retired = Runnable { closed.add("old") }
        assertEquals("", connect(first, retired))
        PcPairing.detach(retired)
        assertEquals("", connect(first) { closed.add("one") })
        assertEquals("", connect(first) { closed.add("two") })
        assertEquals("", connect(second) { closed.add("other") })
        assertTrue(PcPairing.revoke(context, first))
        assertEquals(listOf("one", "two"), closed)
        PcPairing.load(context)
        assertEquals("pairing_required", connect(first))
        assertEquals("", connect(second))
    }
}
