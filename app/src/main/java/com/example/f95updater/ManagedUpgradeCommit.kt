package com.example.f95updater

import android.content.Context
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Where a live Winlator game currently points, relative to an in-flight upgrade. */
object ManagedUpgradeWinlatorVerification {
    enum class Location { NewPath, OldPath, Unknown }

    fun classify(
        gamePath: String?,
        executablePath: String?,
        plan: ManagedUpgradeWinlatorPlan,
    ): Location {
        val game = normalize(gamePath)
        val executable = normalize(executablePath)
        if (game == null || executable == null) return Location.Unknown
        if (game == normalize(plan.newGamePath) && executable == normalize(plan.newExecutablePath)) {
            return Location.NewPath
        }
        if (game == normalize(plan.oldGamePath) && executable == normalize(plan.oldExecutablePath)) {
            return Location.OldPath
        }
        return Location.Unknown
    }

    private fun normalize(path: String?): String? {
        val raw = path?.trim()?.takeIf { it.isNotBlank() } ?: return null
        return runCatching { canonicalManagedGamePath(raw) }.getOrNull()
    }
}

sealed interface ManagedUpgradeRecoveryOutcome {
    data object None : ManagedUpgradeRecoveryOutcome
    data class Discarded(val label: String, val reason: String) : ManagedUpgradeRecoveryOutcome
    data class Completed(val result: ManagedUpgradeResult) : ManagedUpgradeRecoveryOutcome
    data class Resolved(val label: String, val message: String, val managedGameId: String?) :
        ManagedUpgradeRecoveryOutcome
    data class NeedsUserAction(val issue: ManagedUpgradeRecoveryIssue) : ManagedUpgradeRecoveryOutcome
    data class Failed(val message: String) : ManagedUpgradeRecoveryOutcome
}

enum class ManagedUpgradeRecoveryChoice {
    KeepUpgraded,
    KeepOriginal,
    AdoptExistingRecord,
    UseJournaledRecord,
    KeepBoth,
    ArchiveTransaction,
}

data class ManagedUpgradeRecoveryConflict(
    val managedGameId: String,
    val label: String,
    val versionName: String,
    val storagePath: String,
)

data class ManagedUpgradeRecoveryIssue(
    val journalSavedAt: Long,
    val label: String,
    val oldRootPath: String,
    val newRootPath: String,
    val oldFolderExists: Boolean,
    val newFolderExists: Boolean,
    val message: String,
    val choices: Set<ManagedUpgradeRecoveryChoice>,
    val conflicts: List<ManagedUpgradeRecoveryConflict>,
)

internal sealed interface ManagedUpgradeWinlatorRead {
    data class Found(val game: WinlatorApi.ManagedGame) : ManagedUpgradeWinlatorRead
    data object Missing : ManagedUpgradeWinlatorRead
    data class Blocked(val message: String) : ManagedUpgradeWinlatorRead
}

internal typealias ManagedUpgradeWinlatorReader =
    suspend (Context, String) -> ManagedUpgradeWinlatorRead

private val managedUpgradeRecoveryMutex = Mutex()

internal suspend fun inspectWinlatorManagedGame(
    context: Context,
    gameId: String,
): ManagedUpgradeWinlatorRead =
    when (val read = WinlatorClient.getGame(context.applicationContext, gameId)) {
        is WinlatorClient.Read.Ok ->
            runCatching { WinlatorApi.ManagedGame.parse(JSONObject(read.payload)) }
                .onFailure { AppLog.w("ManagedUpgrade", "Could not parse Winlator game $gameId", it) }
                .fold(
                    onSuccess = { ManagedUpgradeWinlatorRead.Found(it) },
                    onFailure = {
                        ManagedUpgradeWinlatorRead.Blocked(
                            "Winlator returned an unreadable record for this game.",
                        )
                    },
                )
        is WinlatorClient.Read.Err -> {
            AppLog.w("ManagedUpgrade", "Winlator read failed for $gameId: ${read.code}: ${read.message}")
            if (read.code == "GAME_NOT_FOUND") {
                ManagedUpgradeWinlatorRead.Missing
            } else {
                ManagedUpgradeWinlatorRead.Blocked("${read.code}: ${read.message}")
            }
        }
        is WinlatorClient.Read.Unavailable -> {
            AppLog.w("ManagedUpgrade", "Winlator unavailable while reading $gameId: ${read.reason}")
            ManagedUpgradeWinlatorRead.Blocked(read.reason)
        }
    }

internal suspend fun readWinlatorManagedGame(
    context: Context,
    gameId: String,
): WinlatorApi.ManagedGame? =
    (inspectWinlatorManagedGame(context, gameId) as? ManagedUpgradeWinlatorRead.Found)?.game

/** Replaces the prospective Winlator binding with one rebuilt from the verified live game. */
internal fun applyLiveWinlatorBinding(
    replacement: ManagedGame,
    live: WinlatorApi.ManagedGame?,
): ManagedGame {
    if (live == null) return replacement
    val binding = replacement.runnerBindings
        .filterIsInstance<ManagedRunnerBinding.Winlator>()
        .singleOrNull() ?: return replacement
    val refreshed = refreshManagedWinlatorBinding(binding, live.toInstalledApp())
    return validateManagedGame(
        replacement.copy(
            runnerBindings = replacement.runnerBindings.map {
                if (it.kind == ManagedRunnerKind.Winlator) refreshed else it
            },
        ),
    )
}

internal fun uniqueUpgradedFolder(parent: File, oldName: String): File {
    val base = "upgraded_to_delete_$oldName"
    var candidate = File(parent, base)
    var index = 2
    while (candidate.exists()) {
        candidate = File(parent, "${base}_$index")
        index++
    }
    return candidate
}

/**
 * Commits the AGM store relocation, then performs best-effort cleanup. Only a store-relocation
 * failure throws; cleanup problems are surfaced as warnings on the returned result.
 */
internal suspend fun commitManagedUpgrade(
    context: Context,
    state: ManagedUpgradePendingState,
    live: WinlatorApi.ManagedGame?,
    restoreMissingRecord: Boolean = false,
): ManagedUpgradeResult {
    val appContext = context.applicationContext
    val replacement = applyLiveWinlatorBinding(state.replacementGame, live)
    val store = ManagedGameStore(appContext)
    val relocated = if (restoreMissingRecord) {
        store.recoverRelocation(state.oldCanonicalPath, replacement)
    } else {
        store.relocate(state.oldCanonicalPath, replacement)
    }
    AppLog.i(
        "ManagedUpgrade",
        "Store relocation committed id=${relocated.id} path=${relocated.canonicalPath}",
    )
    ManagedUpgradePendingStore.clear(appContext)

    val warnings = mutableListOf<String>()
    val archive = state.sourceArchivePath?.takeIf { it.isNotBlank() }?.let(::File)
    val archiveOutcome = resolveCommittedSourceArchive(archive, state.deleteSourceArchive, warnings)

    val oldRoot = File(state.oldRootPath)
    var remainingOld = oldRoot
    var renamed = false
    if (oldRoot.isDirectory) {
        val parent = oldRoot.parentFile
        val target = parent?.let { uniqueUpgradedFolder(it, oldRoot.name) }
        renamed = target != null && runCatching { oldRoot.renameTo(target) }
            .onFailure { AppLog.w("ManagedUpgrade", "Could not rename ${oldRoot.absolutePath}", it) }
            .getOrDefault(false)
        if (renamed && target != null) {
            remainingOld = target
        } else {
            warnings += "The previous folder could not be renamed; delete ${oldRoot.name} yourself " +
                "once the upgrade is verified."
        }
    }
    if (remainingOld.isDirectory) {
        val marker = File(remainingOld, MANAGED_GAME_OWNERSHIP_FILE)
        if (marker.isFile && !runCatching { marker.delete() }.getOrDefault(false)) {
            AppLog.w("ManagedUpgrade", "Could not remove stale marker ${marker.absolutePath}")
            warnings += "The previous folder still carries an AGM ownership marker."
        }
    }
    writeUpgradeInstallMarker(state, relocated, remainingOld)
    AppLog.i(
        "ManagedUpgrade",
        "Cleanup done renamed=$renamed archive=$archiveOutcome warnings=${warnings.size}",
    )
    return ManagedUpgradeResult(
        managedGameId = relocated.id,
        label = relocated.label,
        newFolder = relocated.storagePath,
        oldFolder = remainingOld.absolutePath,
        oldFolderRenamed = renamed,
        saveItemsCopied = state.saveItemsCopied,
        sourceArchiveName = archive?.name,
        sourceArchiveOutcome = archiveOutcome,
        warnings = warnings,
    )
}

/**
 * Decides — and, where asked to, performs — what happens to the archive the upgrade installed from.
 *
 * The caller has already recorded *this* upgrade's delete-after-install choice, so the preference is
 * never re-read here. Only a deletion AGM was asked for, on a file that was still there, can fail:
 * an archive that had already been moved or removed is reported as [ManagedUpgradeSourceArchiveOutcome.AlreadyAbsent]
 * and warns about nothing, because AGM neither removed it nor failed to.
 */
private fun resolveCommittedSourceArchive(
    archive: File?,
    deleteRequested: Boolean,
    warnings: MutableList<String>,
): ManagedUpgradeSourceArchiveOutcome {
    if (archive == null) return ManagedUpgradeSourceArchiveOutcome.NotRequested
    if (!deleteRequested) {
        AppLog.i("ManagedUpgrade", "Keeping ${archive.name}: this upgrade did not ask for its deletion")
        return ManagedUpgradeSourceArchiveOutcome.NotRequested
    }
    if (!runCatching { archive.exists() }.getOrDefault(false)) {
        AppLog.i("ManagedUpgrade", "Source archive ${archive.name} was already gone; nothing to delete")
        return ManagedUpgradeSourceArchiveOutcome.AlreadyAbsent
    }
    if (!runCatching { archive.canWrite() }.getOrDefault(false)) {
        AppLog.w("ManagedUpgrade", "Source archive ${archive.absolutePath} is not writable; keeping it")
        warnings += "The source archive ${archive.name} is read-only, so AGM kept it; remove it yourself."
        return ManagedUpgradeSourceArchiveOutcome.Failed
    }
    val deleted = runCatching { archive.delete() }
        .onFailure { AppLog.w("ManagedUpgrade", "Could not delete ${archive.absolutePath}", it) }
        .getOrDefault(false)
    if (deleted) return ManagedUpgradeSourceArchiveOutcome.Deleted
    warnings += "The source archive ${archive.name} could not be deleted; remove it yourself."
    return ManagedUpgradeSourceArchiveOutcome.Failed
}

private fun writeUpgradeInstallMarker(
    state: ManagedUpgradePendingState,
    relocated: ManagedGame,
    remainingOld: File,
) {
    val archive = state.sourceArchivePath?.takeIf { it.isNotBlank() }?.let(::File)
    val marker = JSONObject().apply {
        put("schemaVersion", 1)
        put("source", "agm-managed-upgrade")
        put("sourceArchive", archive?.name ?: JSONObject.NULL)
        put(
            "detectedVersion",
            archive?.name?.let { JoiPlayVersionDetector.extractVersionFromArchiveName(it) } ?: JSONObject.NULL,
        )
        put("installedAt", SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.US).format(Date()))
        put("managedGameId", relocated.id)
        put("previousFolderPath", state.oldRootPath)
        put(
            "rollbackFolderPath",
            if (remainingOld.isDirectory) remainingOld.absolutePath else JSONObject.NULL,
        )
        put("previousInstalledVersion", state.originalGame.versionName.ifBlank { JSONObject.NULL })
        put("appLabel", relocated.label)
    }
    runCatching {
        File(relocated.storagePath, JoiPlayVersionDetector.INSTALL_MARKER_FILE)
            .writeText(marker.toString(2), Charsets.UTF_8)
    }.onFailure { AppLog.w("ManagedUpgrade", "Could not write the AGM install marker", it) }
}

internal fun discardUpgradedFolder(state: ManagedUpgradePendingState): Boolean {
    val newRoot = File(state.newRootPath)
    if (!newRoot.exists()) return true
    val deleted = runCatching { newRoot.deleteRecursively() }
        .onFailure { AppLog.w("ManagedUpgrade", "Could not delete ${newRoot.absolutePath}", it) }
        .getOrDefault(false)
    if (!deleted) AppLog.w("ManagedUpgrade", "Left behind partial upgrade folder ${newRoot.absolutePath}")
    return deleted
}

/**
 * Resolves an upgrade that was interrupted by process death. Must run before the first installed
 * library snapshot so the UI never shows a stale managed path.
 */
suspend fun recoverPendingManagedUpgrade(context: Context): ManagedUpgradeRecoveryOutcome {
    return recoverPendingManagedUpgrade(context, ::inspectWinlatorManagedGame)
}

internal suspend fun recoverPendingManagedUpgrade(
    context: Context,
    reader: ManagedUpgradeWinlatorReader,
): ManagedUpgradeRecoveryOutcome {
    return managedUpgradeRecoveryMutex.withLock {
        recoverPendingManagedUpgradeLocked(context, reader)
    }
}

private suspend fun recoverPendingManagedUpgradeLocked(
    context: Context,
    reader: ManagedUpgradeWinlatorReader,
): ManagedUpgradeRecoveryOutcome {
    val appContext = context.applicationContext
    val state = ManagedUpgradePendingStore.load(appContext) ?: return ManagedUpgradeRecoveryOutcome.None
    AppLog.i(
        "ManagedUpgrade",
        "Recovering interrupted upgrade phase=${state.phase} game=${state.managedGameId} " +
            "old=${state.oldRootPath} new=${state.newRootPath}",
    )
    return when (state.phase) {
        ManagedUpgradePhase.SavesPending -> {
            discardUpgradedFolder(state)
            ManagedUpgradePendingStore.clear(appContext)
            ManagedUpgradeRecoveryOutcome.Discarded(
                state.label,
                "AGM was closed before ${state.label}'s save data finished copying, so the unfinished " +
                    "upgrade folder was removed. The installed game was not changed.",
            )
        }

        ManagedUpgradePhase.StoreRelocationPending -> finishRelocation(appContext, state, live = null)

        ManagedUpgradePhase.WinlatorRequested -> {
            val plan = state.winlator
                ?: return finishRelocation(appContext, state, live = null)
            when (val read = reader(appContext, plan.winlatorGameId)) {
                is ManagedUpgradeWinlatorRead.Found ->
                    when (
                        ManagedUpgradeWinlatorVerification.classify(
                            read.game.gamePath,
                            read.game.executablePath,
                            plan,
                        )
                    ) {
                        ManagedUpgradeWinlatorVerification.Location.NewPath ->
                            finishRelocation(appContext, state, read.game)
                        ManagedUpgradeWinlatorVerification.Location.OldPath ->
                            discardPendingManagedUpgrade(appContext, state)
                        ManagedUpgradeWinlatorVerification.Location.Unknown ->
                            recoveryIssue(
                                appContext,
                                state,
                                "Winlator points to paths outside both recorded folders. Check the game in " +
                                    "Winlator before choosing which folder AGM should keep.",
                                allowChoices = false,
                            )
                    }
                ManagedUpgradeWinlatorRead.Missing ->
                    recoveryIssue(
                        appContext,
                        state,
                        "Winlator no longer has the recorded game entry. Choose which verified folder AGM " +
                            "should keep; its Winlator registration will be rebuilt separately.",
                        allowChoices = true,
                    )
                is ManagedUpgradeWinlatorRead.Blocked ->
                    recoveryIssue(
                        appContext,
                        state,
                        "AGM could not verify Winlator: ${read.message}",
                        allowChoices = false,
                    )
            }
        }

        ManagedUpgradePhase.WinlatorRollbackRequested -> {
            val plan = state.winlator
                ?: return ManagedUpgradeRecoveryOutcome.Failed(
                    "An interrupted Winlator rollback for ${state.label} has no recorded paths. " +
                        "Both folders were kept.",
                )
            when (val read = reader(appContext, plan.winlatorGameId)) {
                is ManagedUpgradeWinlatorRead.Found ->
                    when (
                        ManagedUpgradeWinlatorVerification.classify(
                            read.game.gamePath,
                            read.game.executablePath,
                            plan,
                        )
                    ) {
                        ManagedUpgradeWinlatorVerification.Location.OldPath ->
                            discardPendingManagedUpgrade(appContext, state)
                        else -> recoveryIssue(
                            appContext,
                            state,
                            "${state.label} is in an inconsistent state: Winlator was not confirmed back " +
                                "on the original folder.",
                            allowChoices = false,
                        )
                    }
                ManagedUpgradeWinlatorRead.Missing ->
                    recoveryIssue(
                        appContext,
                        state,
                        "Winlator no longer has the recorded game entry. Choose which verified folder AGM " +
                            "should keep; its Winlator registration will be rebuilt separately.",
                        allowChoices = true,
                    )
                is ManagedUpgradeWinlatorRead.Blocked ->
                    recoveryIssue(
                        appContext,
                        state,
                        "AGM could not verify Winlator: ${read.message}",
                        allowChoices = false,
                    )
            }
        }
    }
}

private suspend fun recoveryIssue(
    context: Context,
    state: ManagedUpgradePendingState,
    message: String,
    allowChoices: Boolean,
): ManagedUpgradeRecoveryOutcome.NeedsUserAction {
    val oldExists = File(state.oldRootPath).isDirectory
    val newExists = File(state.newRootPath).isDirectory
    val recordedPaths = setOf(state.oldCanonicalPath, state.newCanonicalPath)
    val conflicts = ManagedGameStore(context.applicationContext).get()
        .filter { it.id != state.managedGameId && it.canonicalPath in recordedPaths }
    val conflictInfo = conflicts.map {
        ManagedUpgradeRecoveryConflict(
            managedGameId = it.id,
            label = it.label,
            versionName = it.versionName,
            storagePath = it.storagePath,
        )
    }
    val choices = if (allowChoices) {
        buildSet {
            if (conflicts.isEmpty()) {
                if (newExists) add(ManagedUpgradeRecoveryChoice.KeepUpgraded)
                if (oldExists) add(ManagedUpgradeRecoveryChoice.KeepOriginal)
            } else {
                add(ManagedUpgradeRecoveryChoice.AdoptExistingRecord)
                if (oldExists || newExists) add(ManagedUpgradeRecoveryChoice.UseJournaledRecord)
                if (newExists) add(ManagedUpgradeRecoveryChoice.KeepBoth)
                add(ManagedUpgradeRecoveryChoice.ArchiveTransaction)
            }
        }
    } else {
        emptySet()
    }
    return ManagedUpgradeRecoveryOutcome.NeedsUserAction(
        ManagedUpgradeRecoveryIssue(
            journalSavedAt = state.savedAt,
            label = state.label,
            oldRootPath = state.oldRootPath,
            newRootPath = state.newRootPath,
            oldFolderExists = oldExists,
            newFolderExists = newExists,
            message = message,
            choices = choices,
            conflicts = conflictInfo,
        ),
    )
}

private fun discardPendingManagedUpgrade(
    context: Context,
    state: ManagedUpgradePendingState,
): ManagedUpgradeRecoveryOutcome.Discarded {
    discardUpgradedFolder(state)
    ManagedUpgradePendingStore.clear(context)
    return ManagedUpgradeRecoveryOutcome.Discarded(
        state.label,
        "${state.label} kept its original installation and the unfinished upgraded folder was discarded.",
    )
}

suspend fun resolvePendingManagedUpgrade(
    context: Context,
    journalSavedAt: Long,
    choice: ManagedUpgradeRecoveryChoice,
    conflictRecordId: String? = null,
    onProgress: (ManagedUpgradeRecoveryProgress) -> Unit = {},
): ManagedUpgradeRecoveryOutcome =
    resolvePendingManagedUpgrade(
        context,
        journalSavedAt,
        choice,
        ::inspectWinlatorManagedGame,
        conflictRecordId,
        onProgress,
    )

internal suspend fun resolvePendingManagedUpgrade(
    context: Context,
    journalSavedAt: Long,
    choice: ManagedUpgradeRecoveryChoice,
    reader: ManagedUpgradeWinlatorReader,
    conflictRecordId: String? = null,
    onProgress: (ManagedUpgradeRecoveryProgress) -> Unit = {},
): ManagedUpgradeRecoveryOutcome = managedUpgradeRecoveryMutex.withLock {
    val appContext = context.applicationContext
    val state = ManagedUpgradePendingStore.load(appContext) ?: return@withLock ManagedUpgradeRecoveryOutcome.None
    if (state.savedAt != journalSavedAt) {
        return@withLock recoverPendingManagedUpgradeLocked(appContext, reader)
    }
    val plan = state.winlator
        ?: return@withLock ManagedUpgradeRecoveryOutcome.Failed(
            "The interrupted update has no Winlator recovery record.",
        )
    when (val read = reader(appContext, plan.winlatorGameId)) {
        is ManagedUpgradeWinlatorRead.Found -> {
            val location = ManagedUpgradeWinlatorVerification.classify(
                read.game.gamePath,
                read.game.executablePath,
                plan,
            )
            when {
                choice == ManagedUpgradeRecoveryChoice.KeepUpgraded &&
                    location == ManagedUpgradeWinlatorVerification.Location.NewPath ->
                    finishRelocation(appContext, state, read.game)
                choice == ManagedUpgradeRecoveryChoice.KeepOriginal &&
                    location == ManagedUpgradeWinlatorVerification.Location.OldPath ->
                    discardPendingManagedUpgrade(appContext, state)
                else -> recoveryIssue(
                    appContext,
                    state,
                    "Winlator's current paths do not match that choice. Nothing was changed.",
                    allowChoices = false,
                )
            }
        }
        ManagedUpgradeWinlatorRead.Missing -> {
            val issue = recoveryIssue(
                appContext,
                state,
                "Winlator no longer has the recorded game entry.",
                allowChoices = true,
            ).issue
            if (issue.conflicts.isNotEmpty()) {
                return@withLock resolveManagedUpgradeConflict(
                    appContext,
                    state,
                    issue,
                    choice,
                    conflictRecordId,
                    onProgress,
                )
            }
            when (choice) {
            ManagedUpgradeRecoveryChoice.KeepUpgraded -> {
                if (!File(state.newRootPath).isDirectory) {
                    return@withLock recoveryIssue(
                        appContext,
                        state,
                        "The upgraded folder is no longer present. Nothing was changed.",
                        allowChoices = true,
                    )
                }
                val replacement = state.replacementGame.copy(
                    runnerBindings = state.replacementGame.runnerBindings.map {
                        if (it is ManagedRunnerBinding.Winlator) {
                            markWinlatorRegistrationMissing(it)
                        } else {
                            it
                        }
                    },
                )
                finishRelocation(
                    appContext,
                    state.copy(replacementGame = replacement),
                    live = null,
                    restoreMissingRecord = true,
                )
            }
            ManagedUpgradeRecoveryChoice.KeepOriginal -> {
                if (!File(state.oldRootPath).isDirectory) {
                    return@withLock recoveryIssue(
                        appContext,
                        state,
                        "The original folder is no longer present. Nothing was changed.",
                        allowChoices = true,
                    )
                }
                discardPendingManagedUpgrade(appContext, state)
            }
            else -> recoveryIssue(
                appContext,
                state,
                "That recovery choice is no longer available.",
                allowChoices = true,
            )
            }
        }
        is ManagedUpgradeWinlatorRead.Blocked ->
            recoveryIssue(
                appContext,
                state,
                "AGM could not verify Winlator: ${read.message}",
                allowChoices = false,
            )
    }
}

private suspend fun resolveManagedUpgradeConflict(
    context: Context,
    state: ManagedUpgradePendingState,
    issue: ManagedUpgradeRecoveryIssue,
    choice: ManagedUpgradeRecoveryChoice,
    conflictRecordId: String?,
    onProgress: (ManagedUpgradeRecoveryProgress) -> Unit,
): ManagedUpgradeRecoveryOutcome {
    val store = ManagedGameStore(context)
    val conflicts = issue.conflicts.mapNotNull { store.find(it.managedGameId) }
    if (conflicts.size != issue.conflicts.size) {
        return recoveryIssue(
            context,
            state,
            "A conflicting managed-game record changed. Review the refreshed choices.",
            allowChoices = true,
        )
    }
    onProgress(ManagedUpgradeRecoveryProgress("Backing up AGM data"))
    val recoveryArchive = runCatching {
        archiveManagedUpgradeRecovery(context, state, conflicts)
    }.getOrElse {
        return ManagedUpgradeRecoveryOutcome.Failed(
            "AGM could not create the required recovery backup: ${it.message}",
        )
    }
    AppLog.i("ManagedUpgrade", "Conflict recovery backup=$recoveryArchive choice=$choice")
    return runCatching {
        when (choice) {
            ManagedUpgradeRecoveryChoice.AdoptExistingRecord -> {
                val existing = conflicts.singleOrNull { it.id == conflictRecordId }
                    ?: error("Choose the managed-game record that should own the folder.")
                val source = if (existing.canonicalPath == state.newCanonicalPath) {
                    state.replacementGame
                } else {
                    state.originalGame
                }
                val mergedBindings = mergeManagedRunnerBindings(
                    source.runnerBindings,
                    existing.runnerBindings,
                ).map {
                    if (it is ManagedRunnerBinding.Winlator) {
                        markWinlatorRegistrationMissing(it)
                    } else {
                        it
                    }
                }
                val defaultRunner = existing.defaultRunner.takeIf { kind ->
                    mergedBindings.any { it.kind == kind && it.enabled && it.compatible }
                } ?: source.defaultRunner
                val recovered = validateManagedGame(
                    source.copy(
                        id = existing.id,
                        canonicalPath = existing.canonicalPath,
                        storagePath = existing.storagePath,
                        storageFolderName = existing.storageFolderName,
                        label = existing.label,
                        createdAt = existing.createdAt,
                        defaultRunner = defaultRunner,
                        runnerBindings = mergedBindings,
                    ),
                )
                val stored = store.resolveRecoveryRecord(recovered, emptySet())
                ManagedUpgradePendingStore.clear(context)
                ManagedUpgradeRecoveryOutcome.Resolved(
                    stored.label,
                    "Adopted the existing ${stored.label} record and cleared the interrupted update.",
                    stored.id,
                )
            }
            ManagedUpgradeRecoveryChoice.UseJournaledRecord -> {
                val base = when {
                    File(state.newRootPath).isDirectory -> state.replacementGame
                    File(state.oldRootPath).isDirectory -> state.originalGame
                    else -> error("Neither recorded game folder exists.")
                }
                val recovered = markReplacementWinlatorMissing(base)
                val stored = store.resolveRecoveryRecord(recovered, conflicts.map { it.id }.toSet())
                ManagedUpgradePendingStore.clear(context)
                ManagedUpgradeRecoveryOutcome.Resolved(
                    stored.label,
                    "Used the journaled ${stored.label} record. Conflicting records remain in the recovery backup.",
                    stored.id,
                )
            }
            ManagedUpgradeRecoveryChoice.KeepBoth -> {
                val sourceRoot = File(state.newRootPath)
                require(sourceRoot.isDirectory) { "The upgraded folder no longer exists." }
                val targetOccupied = conflicts.any { it.canonicalPath == state.newCanonicalPath }
                val targetRoot = if (targetOccupied) {
                    copyManagedUpgradeFolder(sourceRoot, onProgress)
                } else {
                    sourceRoot
                }
                val recovered = markReplacementWinlatorMissing(
                    recoveryGameAt(
                        state.replacementGame.copy(
                            label = "${state.replacementGame.label} (recovered update)",
                        ),
                        sourceRoot,
                        targetRoot,
                    ),
                )
                val stored = runCatching {
                    store.resolveRecoveryRecord(recovered, emptySet())
                }.getOrElse {
                    if (targetRoot != sourceRoot) targetRoot.deleteRecursively()
                    throw it
                }
                ManagedUpgradePendingStore.clear(context)
                ManagedUpgradeRecoveryOutcome.Resolved(
                    stored.label,
                    "Kept every existing record and added ${stored.label} separately.",
                    stored.id,
                )
            }
            ManagedUpgradeRecoveryChoice.ArchiveTransaction -> {
                ManagedUpgradePendingStore.clear(context)
                ManagedUpgradeRecoveryOutcome.Resolved(
                    state.label,
                    "Archived the interrupted update without changing any managed-game record or folder.",
                    null,
                )
            }
            else -> error("That choice does not resolve a record conflict.")
        }
    }.getOrElse {
        AppLog.e("ManagedUpgrade", "Conflict recovery failed for ${state.label}", it)
        ManagedUpgradeRecoveryOutcome.Failed(
            "AGM could not resolve the record conflict: ${it.message}. The backup and every folder were kept.",
        )
    }
}

private suspend fun finishRelocation(
    context: Context,
    state: ManagedUpgradePendingState,
    live: WinlatorApi.ManagedGame?,
    restoreMissingRecord: Boolean = false,
): ManagedUpgradeRecoveryOutcome =
    runCatching { commitManagedUpgrade(context, state, live, restoreMissingRecord) }
        .fold(
            onSuccess = { ManagedUpgradeRecoveryOutcome.Completed(it) },
            onFailure = {
                AppLog.e("ManagedUpgrade", "Recovery relocation failed for ${state.label}", it)
                ManagedUpgradeRecoveryOutcome.Failed(
                    "AGM could not finish the interrupted upgrade of ${state.label}: ${it.message}. " +
                        "Both folders were kept.",
                )
            },
        )
