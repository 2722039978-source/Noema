package dev.noema.storage

import android.content.Context
import android.os.SystemClock
import dev.noema.agent.ModelCredential
import dev.noema.agent.ModelCredentialProvider
import dev.noema.agent.ModelProfile
import dev.noema.agent.httpsOrigin
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.net.URI
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

enum class CredentialPurpose { ModelApi, McpApi, SshSecret, SearchApi }

@ConsistentCopyVisibility
data class CredentialBinding private constructor(
    val id: String,
    val origin: String,
    val purpose: CredentialPurpose,
) {
    init {
        require(id.isNotBlank() && id.length <= 160 && id.none(Char::isISOControl))
        val endpoint = URI(origin)
        require(when (purpose) {
            CredentialPurpose.ModelApi -> dev.noema.agent.modelOrigin(endpoint) == origin
            CredentialPurpose.McpApi, CredentialPurpose.SearchApi -> httpsOrigin(endpoint) == origin
            CredentialPurpose.SshSecret -> sshOrigin(requireNotNull(endpoint.host), endpoint.port) == origin
        })
    }

    companion object {
        fun forModel(profile: ModelProfile) =
            forModelProfile(profile.profileId, dev.noema.agent.modelOrigin(profile.endpoint))

        fun forModelProfile(profileId: String, origin: String) =
            CredentialBinding(profileId, origin, CredentialPurpose.ModelApi)

        fun forMcp(serverId: String, endpoint: URI) =
            CredentialBinding(serverId, httpsOrigin(endpoint), CredentialPurpose.McpApi)

        fun forSearch(providerId: String, endpoint: URI) =
            CredentialBinding(providerId, httpsOrigin(endpoint), CredentialPurpose.SearchApi)

        fun forSsh(profileId: String, host: String, port: Int) =
            CredentialBinding(profileId, sshOrigin(host, port), CredentialPurpose.SshSecret)

        private fun sshOrigin(host: String, port: Int): String {
            require(port in 1..65535 && host.isNotBlank() && host.length <= 253 &&
                host.none { it.isWhitespace() || it.isISOControl() || it in "/@%?#\\" })
            val address = host.removeSurrounding("[", "]").lowercase(Locale.ROOT)
            val uri = try {
                URI("ssh", null, address, port, null, null, null)
            } catch (invalid: java.net.URISyntaxException) {
                throw IllegalArgumentException("Invalid SSH host", invalid)
            }
            require(uri.host != null && uri.port == port)
            return uri.toASCIIString()
        }
    }
}

sealed interface CredentialStatus {
    data object Missing : CredentialStatus
    data class Available(val choice: KeyStorageChoice) : CredentialStatus
    data object Invalidated : CredentialStatus
}

enum class CredentialWriteFailure { InvalidKey, ApprovalExpired, StorageUnavailable }

sealed interface CredentialWrite {
    data class Stored(val choice: KeyStorageChoice) : CredentialWrite
    data class NeedsChoice(val offer: CredentialFallbackOffer) : CredentialWrite
    data class Failed(val reason: CredentialWriteFailure) : CredentialWrite
}

class CredentialFallbackOffer internal constructor(
    internal val owner: CredentialBinding,
    internal val nonce: UUID,
    val debugAvailable: Boolean,
)
class CredentialDebugConfirmation internal constructor(internal val owner: CredentialBinding, internal val nonce: UUID)

/** Install from trusted settings only. The app-scoped instance owns volatile selections and acknowledgments. */
class AndroidCredentialStore(
    context: Context,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ModelCredentialProvider {
    private enum class ConfirmationPhase { Choice, MemoryOnly, Debug }
    private class Pending(val nonce: UUID, val expiresAt: Long, val digest: ByteArray, val phase: ConfirmationPhase)
    private class CredentialLease {
        @Volatile var current = true
    }

    private val vault = CredentialVault(context.applicationContext)
    private val memory = mutableMapOf<CredentialBinding, ByteArray>()
    private val leases = mutableMapOf<CredentialBinding, CredentialLease>()
    private val approvals = linkedMapOf<CredentialBinding, Pending>()

    suspend fun status(binding: CredentialBinding): CredentialStatus = serialized {
        if (binding in memory) return@serialized CredentialStatus.Available(KeyStorageChoice.MemoryOnly)
        when (val current = vault.read(binding)) {
            VaultRead.Missing -> CredentialStatus.Missing
            VaultRead.Invalidated -> CredentialStatus.Invalidated
            is VaultRead.Ready -> {
                current.secret.fill(0)
                CredentialStatus.Available(current.choice)
            }
        }
    }

    override suspend fun keyFor(profile: ModelProfile): String? = keyFor(CredentialBinding.forModel(profile))

    override suspend fun credentialFor(profile: ModelProfile): ModelCredential? =
        credentialFor(CredentialBinding.forModel(profile))

    suspend fun keyFor(binding: CredentialBinding): String? = credentialFor(binding)?.secret

    /** Read only for the exact configured destination when constructing the authenticated request. */
    suspend fun credentialFor(binding: CredentialBinding): ModelCredential? = serialized {
        val secret = memory[binding]?.decodeToString() ?: run {
            val record = vault.read(binding) as? VaultRead.Ready
            if (record == null) {
                invalidateLease(binding)
                return@serialized null
            }
            try {
                record.secret.decodeToString()
            } finally {
                record.secret.fill(0)
            }
        }
        val lease = leases.getOrPut(binding, ::CredentialLease)
        ModelCredential(secret) { lease.current }
    }

    suspend fun storeHardware(binding: CredentialBinding, secret: ByteArray): CredentialWrite = installing(binding, secret) { bytes ->
        synchronized(approvals) { discardApproval(binding) }
        invalidateLease(binding)
        val protected = vault.protectWithHardware(binding, bytes)
        if (protected == null) fallback(binding, bytes, debugAvailable = true) else persist(binding, protected)
    }

    suspend fun chooseMemoryOnly(offer: CredentialFallbackOffer, secret: ByteArray): CredentialWrite = installing(offer.owner, secret) { bytes ->
        val phase = if (offer.debugAvailable) ConfirmationPhase.Choice else ConfirmationPhase.MemoryOnly
        if (!consume(offer.owner, offer.nonce, phase, bytes)) return@installing approvalExpired()
        installMemoryOnly(offer.owner, bytes)
    }

    /** Direct MemoryOnly choice from the focused local credential editor. */
    suspend fun storeMemoryOnly(binding: CredentialBinding, secret: ByteArray): CredentialWrite = installing(binding, secret) { bytes ->
        synchronized(approvals) { discardApproval(binding) }
        installMemoryOnly(binding, bytes)
    }

    private fun installMemoryOnly(binding: CredentialBinding, bytes: ByteArray): CredentialWrite {
        invalidateLease(binding)
        if (!vault.deactivatePersistent(binding)) return CredentialWrite.Failed(CredentialWriteFailure.StorageUnavailable)
        memory.put(binding, bytes.copyOf())?.fill(0)
        return CredentialWrite.Stored(KeyStorageChoice.MemoryOnly)
    }

    fun requestDebugConfirmation(offer: CredentialFallbackOffer): CredentialDebugConfirmation? = synchronized(approvals) {
        expireApprovals()
        val previous = approvals[offer.owner]?.takeIf {
            it.nonce == offer.nonce && it.phase == ConfirmationPhase.Choice
        } ?: return@synchronized null
        val nonce = UUID.randomUUID()
        approvals[offer.owner] = Pending(nonce, previous.expiresAt, previous.digest, ConfirmationPhase.Debug)
        CredentialDebugConfirmation(offer.owner, nonce)
    }

    suspend fun confirmDebug(confirmation: CredentialDebugConfirmation, secret: ByteArray): CredentialWrite =
        installing(confirmation.owner, secret) { bytes ->
            val (owner, nonce) = confirmation.owner to confirmation.nonce
            if (!consume(owner, nonce, ConfirmationPhase.Debug, bytes)) return@installing approvalExpired()
            invalidateLease(owner)
            val protected = vault.protectWithDegradedKey(owner, bytes, nonce)
            if (protected == null) fallback(owner, bytes, debugAvailable = false) else persist(owner, protected)
        }

    fun cancel(offer: CredentialFallbackOffer) = cancel(offer.owner, offer.nonce)

    fun cancel(confirmation: CredentialDebugConfirmation) = cancel(confirmation.owner, confirmation.nonce)

    /** Invoked from the explicitly confirmed removal flow. */
    suspend fun remove(binding: CredentialBinding): Boolean = serialized {
        synchronized(approvals) { discardApproval(binding) }
        invalidateLease(binding)
        memory.remove(binding)?.fill(0)
        vault.remove(binding)
    }

    private fun invalidateLease(binding: CredentialBinding) {
        leases.remove(binding)?.current = false
    }

    private fun persist(binding: CredentialBinding, protected: ProtectedCredential): CredentialWrite {
        if (!vault.write(binding, protected.envelope)) return CredentialWrite.Failed(CredentialWriteFailure.StorageUnavailable)
        memory.remove(binding)?.fill(0)
        return CredentialWrite.Stored(protected.choice)
    }

    private fun fallback(binding: CredentialBinding, secret: ByteArray, debugAvailable: Boolean): CredentialWrite.NeedsChoice {
        val nonce = UUID.randomUUID()
        val phase = if (debugAvailable) ConfirmationPhase.Choice else ConfirmationPhase.MemoryOnly
        synchronized(approvals) {
            expireApprovals()
            while (approvals.size >= MAX_PENDING) discardApproval(approvals.keys.first())
            approvals[binding] = Pending(nonce, SystemClock.elapsedRealtime() + APPROVAL_MS, digest(secret), phase)
        }
        return CredentialWrite.NeedsChoice(CredentialFallbackOffer(binding, nonce, debugAvailable))
    }

    private fun cancel(binding: CredentialBinding, nonce: UUID) {
        synchronized(approvals) {
            if (approvals[binding]?.nonce == nonce) discardApproval(binding)
        }
    }

    private fun consume(binding: CredentialBinding, nonce: UUID, phase: ConfirmationPhase, secret: ByteArray): Boolean =
        synchronized(approvals) {
            expireApprovals()
            val saved = approvals[binding]?.takeIf { it.nonce == nonce && it.phase == phase } ?: return@synchronized false
            val presented = digest(secret)
            val matches = MessageDigest.isEqual(saved.digest, presented)
            presented.fill(0)
            if (matches) discardApproval(binding)
            matches
        }

    private fun expireApprovals() {
        val now = SystemClock.elapsedRealtime()
        approvals.entries.removeAll { (_, pending) ->
            (now >= pending.expiresAt).also { if (it) pending.digest.fill(0) }
        }
    }

    private fun discardApproval(binding: CredentialBinding) {
        approvals.remove(binding)?.digest?.fill(0)
    }

    private suspend fun installing(binding: CredentialBinding, provided: ByteArray, operation: (ByteArray) -> CredentialWrite): CredentialWrite =
        serialized {
            if (provided.size !in 1..MAX_CREDENTIAL_BYTES) return@serialized invalidKey()
            val bytes = provided.copyOf()
            try {
                if (validCredential(bytes, binding.purpose)) operation(bytes) else invalidKey()
            } finally {
                bytes.fill(0)
            }
        }

    private suspend fun <T> serialized(operation: () -> T): T =
        withContext(ioDispatcher) { keyFileLock.withLock { operation() } }

    private fun approvalExpired() = CredentialWrite.Failed(CredentialWriteFailure.ApprovalExpired)
    private fun invalidKey() = CredentialWrite.Failed(CredentialWriteFailure.InvalidKey)

    private companion object {
        const val APPROVAL_MS = 120_000L
        const val MAX_PENDING = 16
        val keyFileLock = Mutex()

        fun digest(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)
    }
}

internal const val MAX_CREDENTIAL_BYTES = dev.noema.agent.MaxWireCredentialBytes

internal fun validCredential(bytes: ByteArray, purpose: CredentialPurpose): Boolean {
    if (bytes.size !in 1..MAX_CREDENTIAL_BYTES) return false
    if (purpose == CredentialPurpose.SshSecret) {
        return bytes.all { it.toInt() in 0x20..0x7e || it.toInt() == 10 || it.toInt() == 13 } &&
            bytes.any { it.toInt() in 0x21..0x7e }
    }
    return bytes.all { it.toInt() in 0x21..0x7e }
}
