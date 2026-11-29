package dev.noema.storage

internal data class SafGrantStamp(
    val treeUri: String,
    val flags: Int,
    val persistedAt: Long,
    val providerPackage: String,
    val providerUid: Int,
    val providerUpdatedAt: Long,
)

/** Live approvals exist only in this process. Re-selection always invalidates an earlier observation. */
internal class SafGrantEpochs {
    private data class Grant(val stamp: SafGrantStamp, val epoch: Long)

    private var lastEpoch = 0L
    private val grants = mutableMapOf<String, Grant>()

    @Synchronized
    fun observe(workspaceId: String, stamp: SafGrantStamp?): Long? {
        if (stamp == null) {
            grants.remove(workspaceId)
            return null
        }
        val current = grants[workspaceId]
        if (current?.stamp == stamp) return current.epoch
        return (++lastEpoch).also { grants[workspaceId] = Grant(stamp, it) }
    }

    @Synchronized
    fun invalidate(workspaceId: String) {
        grants.remove(workspaceId)
    }
}
