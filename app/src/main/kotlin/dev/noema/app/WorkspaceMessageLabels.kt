package dev.noema.app

import dev.noema.workspace.WorkspaceMessage

internal val WorkspaceMessage.label: Int get() = when (this) {
    WorkspaceMessage.FileInaccessible -> R.string.workspace_tool_file_inaccessible
    WorkspaceMessage.EmptyFile -> R.string.workspace_tool_empty_file
    WorkspaceMessage.ContinueRead -> R.string.workspace_tool_continue_read
    WorkspaceMessage.BinaryRead -> R.string.workspace_tool_binary_read
    WorkspaceMessage.FileReadbackFailed -> R.string.workspace_tool_file_readback_failed
    WorkspaceMessage.TemporaryListDenied -> R.string.workspace_tool_temporary_list_denied
    WorkspaceMessage.ListingName -> R.string.workspace_tool_listing_name
    WorkspaceMessage.ListingFailed -> R.string.workspace_tool_listing_failed
    WorkspaceMessage.TemporaryWriteDenied -> R.string.workspace_tool_temporary_write_denied
    WorkspaceMessage.WriteConflict -> R.string.workspace_tool_write_conflict
    WorkspaceMessage.UnverifiedWrite -> R.string.workspace_tool_unverified_write
    WorkspaceMessage.WriteVerified -> R.string.workspace_tool_write_verified
    WorkspaceMessage.WriteSummary -> R.string.workspace_tool_write_summary
    WorkspaceMessage.ContinueSearch -> R.string.workspace_tool_continue_search
    WorkspaceMessage.SearchStats -> R.string.workspace_tool_search_stats
    WorkspaceMessage.SearchSkipped -> R.string.workspace_tool_search_skipped
    WorkspaceMessage.SearchName -> R.string.workspace_tool_search_name
    WorkspaceMessage.SearchFailed -> R.string.workspace_tool_search_failed
    WorkspaceMessage.DraftFailed -> R.string.workspace_tool_draft_failed
    WorkspaceMessage.DraftStaged -> R.string.workspace_tool_draft_staged
    WorkspaceMessage.StaleSkill -> R.string.workspace_tool_stale_skill
    WorkspaceMessage.WorkspaceMissing -> R.string.workspace_tool_workspace_missing
    WorkspaceMessage.AccessDenied -> R.string.workspace_tool_access_denied
    WorkspaceMessage.LimitExceeded -> R.string.workspace_tool_limit_exceeded
    WorkspaceMessage.FileUnreadable -> R.string.workspace_tool_file_unreadable
    WorkspaceMessage.InvalidArguments -> R.string.workspace_tool_invalid_arguments
    WorkspaceMessage.FileChanged -> R.string.workspace_tool_file_changed
    WorkspaceMessage.EditedDraftUnverified -> R.string.workspace_tool_edited_draft_unverified
    WorkspaceMessage.EditsStaged -> R.string.workspace_tool_edits_staged
    WorkspaceMessage.PathConflict -> R.string.workspace_tool_path_conflict
    WorkspaceMessage.PathsVerified -> R.string.workspace_tool_paths_verified
    WorkspaceMessage.FileUnavailable -> R.string.workspace_tool_file_unavailable
    WorkspaceMessage.VersionChanged -> R.string.workspace_tool_version_changed
    WorkspaceMessage.PropertiesName -> R.string.workspace_tool_properties_name
    WorkspaceMessage.PropertiesUnverified -> R.string.workspace_tool_properties_unverified
    WorkspaceMessage.WorkspaceTarget -> R.string.workspace_tool_workspace_target
    WorkspaceMessage.UnnamedArtifact -> R.string.workspace_tool_unnamed_artifact
}
