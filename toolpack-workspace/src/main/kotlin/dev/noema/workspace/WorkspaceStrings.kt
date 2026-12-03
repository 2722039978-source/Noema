package dev.noema.workspace

import java.util.Locale
import java.util.Properties

enum class WorkspaceMessage {
    FileInaccessible,
    EmptyFile,
    ContinueRead,
    BinaryRead,
    FileReadbackFailed,
    TemporaryListDenied,
    ListingName,
    ListingFailed,
    TemporaryWriteDenied,
    WriteConflict,
    UnverifiedWrite,
    WriteVerified,
    WriteSummary,
    ContinueSearch,
    SearchStats,
    SearchSkipped,
    SearchName,
    SearchFailed,
    DraftFailed,
    DraftStaged,
    StaleSkill,
    WorkspaceMissing,
    AccessDenied,
    LimitExceeded,
    FileUnreadable,
    InvalidArguments,
    FileChanged,
    EditedDraftUnverified,
    EditsStaged,
    PathConflict,
    PathsVerified,
    FileUnavailable,
    VersionChanged,
    PropertiesName,
    PropertiesUnverified,
    WorkspaceTarget,
    UnnamedArtifact,
}

fun interface WorkspaceStrings {
    fun message(key: WorkspaceMessage, vararg arguments: Any): String

    companion object {
        /** Default copy for Kotlin/JVM callers without an Android resource context. */
        val Default: WorkspaceStrings by lazy {
            val templates = Properties()
            requireNotNull(WorkspaceStrings::class.java.getResourceAsStream("/dev/noema/workspace/messages.properties"))
                .bufferedReader(Charsets.UTF_8).use(templates::load)
            WorkspaceStrings { key, args -> String.format(Locale.ROOT, templates.getProperty(key.name), *args) }
        }
    }
}
