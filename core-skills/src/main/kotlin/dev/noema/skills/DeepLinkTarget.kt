package dev.noema.skills

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Only stable IDs cross a navigation boundary. Drawer and CuaOverlay are local UI commands. */
@Serializable
sealed interface DeepLinkTarget {
    @Serializable @SerialName("Home") data object Home : DeepLinkTarget
    @Serializable @SerialName("Chat") data class Chat(val conversationId: String) : DeepLinkTarget
    @Serializable @SerialName("Drawer") data object Drawer : DeepLinkTarget

    @Serializable @SerialName("CuaCenter") data object CuaCenter : DeepLinkTarget
    @Serializable @SerialName("LinuxCenter") data object LinuxCenter : DeepLinkTarget
    @Serializable @SerialName("Library") data object Library : DeepLinkTarget
    @Serializable @SerialName("Workspaces") data object Workspaces : DeepLinkTarget
    @Serializable @SerialName("MemoryBlocks") data object MemoryBlocks : DeepLinkTarget
    @Serializable @SerialName("Connections") data object Connections : DeepLinkTarget

    @Serializable @SerialName("ArtifactPreview") data class ArtifactPreview(val artifactId: String) : DeepLinkTarget
    @Serializable @SerialName("WorkspaceFiles")
    data class WorkspaceFiles(val workspaceId: String, val turnId: String? = null) : DeepLinkTarget
    @Serializable @SerialName("ModelDetail") data class ModelDetail(val profileId: String) : DeepLinkTarget
    @Serializable @SerialName("CuaOverlay") data class CuaOverlay(val sessionId: String) : DeepLinkTarget

    @Serializable @SerialName("Diff") data class Diff(val opId: String) : DeepLinkTarget
    @Serializable @SerialName("TurnAudit")
    data class TurnAudit(val turnId: String, val focusCallId: String? = null) : DeepLinkTarget
    @Serializable @SerialName("NodeAudit") data class NodeAudit(val snapshotId: String) : DeepLinkTarget
    @Serializable @SerialName("Lightbox") data class Lightbox(val galleryId: String, val assetId: String) : DeepLinkTarget
}
