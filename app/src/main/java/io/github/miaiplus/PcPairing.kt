package io.github.miaiplus

import android.app.KeyguardManager
import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.function.BooleanSupplier

internal data class PcPairRequest(val fingerprint: String, val code: String)

/** Trust is local to this installation. The service grant is checked independently on every action. */
internal object PcPairing {
    private const val TRUSTED = "paired_public_key_hashes"
    private val fingerprints = MutableStateFlow<List<String>>(emptyList())
    val paired = fingerprints.asStateFlow()
    private val prompt = MutableStateFlow<PcPairRequest?>(null)
    val pending = prompt.asStateFlow()
    private val clients = mutableMapOf<Runnable, String>()
    @Volatile private var current: Challenge? = null

    private class Challenge(val request: PcPairRequest, val connected: BooleanSupplier) {
        val deadline = SystemClock.elapsedRealtime() + 90_000
        val answered = CountDownLatch(1)
        var outcome: String? = null
            private set

        fun finish(result: String): String {
            outcome?.let { return it }
            outcome = result
            answered.countDown()
            return result
        }

        fun failure(context: Context): String? = when {
            SystemClock.elapsedRealtime() >= deadline -> "pairing_timeout"
            locked(context) -> "device_locked"
            !connected.asBoolean -> "pairing_denied"
            else -> null
        }
    }

    private fun preferences(context: Context) = context.getSharedPreferences("pc_pairing", Context.MODE_PRIVATE)

    @Synchronized fun load(context: Context) {
        fingerprints.value = preferences(context).getStringSet(TRUSTED, emptySet()).orEmpty().sorted()
    }

    private fun save(context: Context, updated: List<String>): Boolean {
        val prefs = preferences(context)
        if (!prefs.edit().putStringSet(TRUSTED, updated.toSet()).commit()) {
            // A failed commit can already have changed the process-local preference cache.
            prefs.edit().putStringSet(TRUSTED, fingerprints.value.toSet()).apply()
            return false
        }
        fingerprints.value = updated.sorted()
        return true
    }

    fun display(fingerprint: String): String = PcWire.displayCode(fingerprint)

    // Lock-free: task admission calls this while holding the provider scheduler lock.
    @JvmStatic fun isPending(): Boolean = current != null

    private fun locked(context: Context) = context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false

    @JvmStatic fun authorize(context: Context, fingerprint: String, code: String, pair: Boolean,
                             connected: BooleanSupplier, disconnect: Runnable): String {
        val challenge: Challenge
        synchronized(this) {
            if (!connected.asBoolean) return "pairing_denied"
            if (!pair) {
                // ADB RSA authorization is the computer trust decision. The
                // app-level fingerprint remains for diagnostics and legacy pairing.
                clients[disconnect] = fingerprint
                return ""
            }
            if (current != null) return "pairing_busy"
            if (locked(context)) return "device_locked"
            challenge = Challenge(PcPairRequest(fingerprint, code), connected)
            // Reserve before checking the scheduler so a concurrent start cannot observe an idle gap.
            current = challenge
            if (BridgeProvider.localBusy()) {
                current = null
                return "pairing_busy"
            }
            prompt.value = challenge.request
        }
        try {
            while (true) {
                challenge.answered.await(250, TimeUnit.MILLISECONDS)
                synchronized(this) {
                    challenge.outcome?.let { return it }
                    challenge.failure(context)?.let { return challenge.finish(it) }
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return synchronized(this) { challenge.finish("pairing_denied") }
        } finally {
            synchronized(this) {
                prompt.value = null
                current = null
            }
        }
    }

    @Synchronized fun respond(context: Context, request: PcPairRequest, allow: Boolean): Boolean {
        val challenge = current ?: return false
        if (request !== challenge.request || challenge.outcome != null) return false
        if (!allow) {
            challenge.finish("pairing_denied")
            return true
        }
        val result = challenge.failure(context) ?: when {
            request.fingerprint in fingerprints.value -> ""
            save(context, fingerprints.value + request.fingerprint) -> ""
            else -> "pairing_denied"
        }
        challenge.finish(result)
        return result.isEmpty()
    }

    @JvmStatic fun detach(disconnect: Runnable) {
        synchronized(this) { clients.remove(disconnect) }
    }

    fun revoke(context: Context, fingerprint: String): Boolean {
        val affected = synchronized(this) {
            if (fingerprint !in fingerprints.value || !save(context, fingerprints.value - fingerprint)) return false
            current?.takeIf { it.request.fingerprint == fingerprint }?.finish("pairing_denied")
            clients.filterValues { it == fingerprint }.keys.toList()
        }
        // Close live sessions before returning, outside the trust lock. Each callback cancels only its own task.
        affected.forEach { it.run() }
        return true
    }
}
