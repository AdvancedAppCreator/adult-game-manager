package com.example.f95updater

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class ManagedUpgradeRecoveryAndroidTest {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val json = Json { ignoreUnknownKeys = true }
    private val createdIds = mutableListOf<String>()
    private lateinit var root: File
    private val missingReader: ManagedUpgradeWinlatorReader =
        { _, _ -> ManagedUpgradeWinlatorRead.Missing }

    @Before
    fun setUp() {
        ManagedUpgradePendingStore.clear(context)
        root = File(context.cacheDir, "managed-upgrade-recovery-${System.nanoTime()}").apply {
            deleteRecursively()
            mkdirs()
        }
    }

    @After
    fun tearDown() {
        runBlocking {
            val store = ManagedGameStore(context)
            createdIds.forEach { store.delete(it) }
            ManagedUpgradePendingStore.clear(context)
            root.deleteRecursively()
            File(context.filesDir, "upgrade_recovery_backups").deleteRecursively()
            File(context.filesDir, "auto_backups").deleteRecursively()
        }
    }

    @Test
    fun recoveryDiscardsAnUpgradeInterruptedBeforeSaveCopy() = runBlocking {
        val oldRoot = gameFolder("old")
        val newRoot = gameFolder("new")
        val game = createGame(oldRoot)
        val state = pendingState(
            phase = ManagedUpgradePhase.SavesPending,
            game = game,
            newRoot = newRoot,
            replacement = game,
        )
        ManagedUpgradePendingStore.save(context, state)

        val outcome = recoverPendingManagedUpgrade(context)

        assertTrue(outcome is ManagedUpgradeRecoveryOutcome.Discarded)
        assertFalse(newRoot.exists())
        assertEquals(oldRoot.absolutePath, ManagedGameStore(context).find(game.id)?.storagePath)
        assertNull(ManagedUpgradePendingStore.load(context))
    }

    @Test
    fun recoveryCommitsRelocationAndPerformsBestEffortCleanup() = runBlocking {
        val oldRoot = gameFolder("old-commit")
        val newRoot = gameFolder("new-commit")
        val archive = File(root, "RecoveryGame-2.0.zip").apply { writeText("archive") }
        val game = createGame(oldRoot)
        val replacement = game.copy(
            canonicalPath = canonicalManagedGamePath(newRoot.absolutePath),
            storagePath = newRoot.absolutePath,
            storageFolderName = newRoot.name,
            versionName = "2.0",
            lastUpdateTime = 200L,
        )
        val state = pendingState(
            phase = ManagedUpgradePhase.StoreRelocationPending,
            game = game,
            newRoot = newRoot,
            replacement = replacement,
            sourceArchive = archive,
            deleteSourceArchive = true,
            saveItemsCopied = 2,
        )
        ManagedUpgradePendingStore.save(context, state)

        val outcome = recoverPendingManagedUpgrade(context)

        assertTrue(outcome is ManagedUpgradeRecoveryOutcome.Completed)
        val completed = outcome as ManagedUpgradeRecoveryOutcome.Completed
        val stored = requireNotNull(ManagedGameStore(context).find(game.id))
        assertEquals(game.id, stored.id)
        assertEquals(newRoot.absolutePath, stored.storagePath)
        assertEquals("2.0", stored.versionName)
        assertEquals(2, completed.result.saveItemsCopied)
        assertFalse(archive.exists())
        assertTrue(
            "the recorded choice was to delete it",
            completed.result.sourceArchiveOutcome.deletionRequested,
        )
        assertEquals(ManagedUpgradeSourceArchiveOutcome.Deleted, completed.result.sourceArchiveOutcome)
        assertFalse(oldRoot.exists())
        val renamedOld = File(completed.result.oldFolder)
        assertTrue(renamedOld.isDirectory)
        assertTrue(renamedOld.name.startsWith("upgraded_to_delete_"))
        assertFalse(File(renamedOld, MANAGED_GAME_OWNERSHIP_FILE).exists())
        val marker = json.decodeFromString(
            ManagedGameOwnership.serializer(),
            File(newRoot, MANAGED_GAME_OWNERSHIP_FILE).readText(),
        )
        assertEquals(game.id, marker.id)
        assertEquals(canonicalManagedGamePath(newRoot.absolutePath), marker.canonicalPath)
        assertNull(ManagedUpgradePendingStore.load(context))
    }

    @Test
    fun concurrentRecoveryCommitsTheJournalOnlyOnce() = runBlocking {
        val oldRoot = gameFolder("old-concurrent")
        val newRoot = gameFolder("new-concurrent")
        val game = createGame(oldRoot)
        val replacement = game.copy(
            canonicalPath = canonicalManagedGamePath(newRoot.absolutePath),
            storagePath = newRoot.absolutePath,
            storageFolderName = newRoot.name,
            versionName = "3.0",
        )
        val state = pendingState(
            phase = ManagedUpgradePhase.StoreRelocationPending,
            game = game,
            newRoot = newRoot,
            replacement = replacement,
        )
        ManagedUpgradePendingStore.save(context, state)

        val outcomes = coroutineScope {
            listOf(
                async(Dispatchers.Default) { recoverPendingManagedUpgrade(context) },
                async(Dispatchers.Default) { recoverPendingManagedUpgrade(context) },
            ).awaitAll()
        }

        assertEquals(1, outcomes.count { it is ManagedUpgradeRecoveryOutcome.Completed })
        assertEquals(1, outcomes.count { it is ManagedUpgradeRecoveryOutcome.None })
        val completed = outcomes.filterIsInstance<ManagedUpgradeRecoveryOutcome.Completed>().single()
        assertTrue(File(completed.result.oldFolder).isDirectory)
        assertTrue(File(completed.result.oldFolder).name.startsWith("upgraded_to_delete_"))
        assertEquals(newRoot.absolutePath, ManagedGameStore(context).find(game.id)?.storagePath)
        assertNull(ManagedUpgradePendingStore.load(context))
    }

    @Test
    fun unknownWinlatorLocationOffersNoUnverifiedChoice() = runBlocking {
        val oldRoot = gameFolder("old-winlator")
        val newRoot = gameFolder("new-winlator")
        val game = createGame(oldRoot)
        val newExecutable = File(newRoot, "Game.exe").apply { writeText("new") }
        val oldExecutable = File(oldRoot, "Game.exe").apply { writeText("old") }
        val replacement = game.copy(
            canonicalPath = canonicalManagedGamePath(newRoot.absolutePath),
            storagePath = newRoot.absolutePath,
            storageFolderName = newRoot.name,
            runnerBindings = listOf(
                ManagedRunnerBinding.Winlator(
                    managedId = "missing-winlator-game",
                    executablePath = newExecutable.absolutePath,
                ),
            ),
            defaultRunner = ManagedRunnerKind.Winlator,
        )
        val state = pendingState(
            phase = ManagedUpgradePhase.WinlatorRequested,
            game = game,
            newRoot = newRoot,
            replacement = replacement,
        ).copy(
            winlator = ManagedUpgradeWinlatorPlan(
                winlatorGameId = "missing-winlator-game",
                oldGamePath = oldRoot.absolutePath,
                oldExecutablePath = oldExecutable.absolutePath,
                newGamePath = newRoot.absolutePath,
                newExecutablePath = newExecutable.absolutePath,
            ),
        )
        ManagedUpgradePendingStore.save(context, state)

        val outcome = recoverPendingManagedUpgrade(context) { _, _ ->
            ManagedUpgradeWinlatorRead.Found(
                WinlatorApi.ManagedGame.parse(
                    org.json.JSONObject(
                        """
                        {
                          "id": "missing-winlator-game",
                          "title": "Recovery Game",
                          "gamePath": "${File(root, "third").absolutePath}",
                          "executablePath": "${File(root, "third/Game.exe").absolutePath}"
                        }
                        """.trimIndent(),
                    ),
                ),
            )
        }

        assertTrue(outcome is ManagedUpgradeRecoveryOutcome.NeedsUserAction)
        assertTrue((outcome as ManagedUpgradeRecoveryOutcome.NeedsUserAction).issue.choices.isEmpty())
        assertTrue(oldRoot.isDirectory)
        assertTrue(newRoot.isDirectory)
        assertEquals(oldRoot.absolutePath, ManagedGameStore(context).find(game.id)?.storagePath)
        assertEquals(state, ManagedUpgradePendingStore.load(context))
    }

    @Test
    fun missingWinlatorEntryCanKeepTheOnlyExistingUpgradedFolder() = runBlocking {
        val oldRoot = gameFolder("old-missing")
        val newRoot = gameFolder("new-missing")
        val game = createGame(oldRoot)
        val newExecutable = File(newRoot, "Game.exe").apply { writeText("new") }
        val replacement = game.copy(
            canonicalPath = canonicalManagedGamePath(newRoot.absolutePath),
            storagePath = newRoot.absolutePath,
            storageFolderName = newRoot.name,
            defaultRunner = ManagedRunnerKind.Winlator,
            runnerBindings = listOf(
                ManagedRunnerBinding.Winlator(
                    managedId = "deleted-winlator-game",
                    executablePath = newExecutable.absolutePath,
                ),
            ),
        )
        val state = pendingState(
            phase = ManagedUpgradePhase.WinlatorRequested,
            game = game,
            newRoot = newRoot,
            replacement = replacement,
        ).copy(
            winlator = ManagedUpgradeWinlatorPlan(
                winlatorGameId = "deleted-winlator-game",
                oldGamePath = oldRoot.absolutePath,
                oldExecutablePath = File(oldRoot, "Game.exe").absolutePath,
                newGamePath = newRoot.absolutePath,
                newExecutablePath = newExecutable.absolutePath,
            ),
        )
        oldRoot.deleteRecursively()
        assertTrue(ManagedGameStore(context).delete(game.id))
        ManagedUpgradePendingStore.save(context, state)
        val pending = recoverPendingManagedUpgrade(context, missingReader)

        assertTrue(pending is ManagedUpgradeRecoveryOutcome.NeedsUserAction)
        val issue = (pending as ManagedUpgradeRecoveryOutcome.NeedsUserAction).issue
        assertEquals(setOf(ManagedUpgradeRecoveryChoice.KeepUpgraded), issue.choices)

        val resolved = resolvePendingManagedUpgrade(
            context,
            issue.journalSavedAt,
            ManagedUpgradeRecoveryChoice.KeepUpgraded,
            missingReader,
        )

        assertTrue(resolved is ManagedUpgradeRecoveryOutcome.Completed)
        val stored = requireNotNull(ManagedGameStore(context).find(game.id))
        assertEquals(newRoot.absolutePath, stored.storagePath)
        val binding = stored.runnerBindings.filterIsInstance<ManagedRunnerBinding.Winlator>().single()
        assertEquals(WINLATOR_REGISTRATION_MISSING, binding.state)
        assertNull(ManagedUpgradePendingStore.load(context))
    }

    @Test
    fun missingWinlatorEntryCanExplicitlyKeepTheOriginalFolder() = runBlocking {
        val oldRoot = gameFolder("old-keep")
        val newRoot = gameFolder("new-discard")
        val game = createGame(oldRoot)
        val newExecutable = File(newRoot, "Game.exe").apply { writeText("new") }
        val replacement = game.copy(
            canonicalPath = canonicalManagedGamePath(newRoot.absolutePath),
            storagePath = newRoot.absolutePath,
            storageFolderName = newRoot.name,
            defaultRunner = ManagedRunnerKind.Winlator,
            runnerBindings = listOf(
                ManagedRunnerBinding.Winlator(
                    managedId = "deleted-winlator-game",
                    executablePath = newExecutable.absolutePath,
                ),
            ),
        )
        val state = pendingState(
            phase = ManagedUpgradePhase.WinlatorRequested,
            game = game,
            newRoot = newRoot,
            replacement = replacement,
        ).copy(
            winlator = ManagedUpgradeWinlatorPlan(
                winlatorGameId = "deleted-winlator-game",
                oldGamePath = oldRoot.absolutePath,
                oldExecutablePath = File(oldRoot, "Game.exe").absolutePath,
                newGamePath = newRoot.absolutePath,
                newExecutablePath = newExecutable.absolutePath,
            ),
        )
        ManagedUpgradePendingStore.save(context, state)
        val issue = (
            recoverPendingManagedUpgrade(context, missingReader) as
                ManagedUpgradeRecoveryOutcome.NeedsUserAction
            ).issue

        val resolved = resolvePendingManagedUpgrade(
            context,
            issue.journalSavedAt,
            ManagedUpgradeRecoveryChoice.KeepOriginal,
            missingReader,
        )

        assertTrue(resolved is ManagedUpgradeRecoveryOutcome.Discarded)
        assertTrue(oldRoot.isDirectory)
        assertFalse(newRoot.exists())
        assertEquals(oldRoot.absolutePath, ManagedGameStore(context).find(game.id)?.storagePath)
        assertNull(ManagedUpgradePendingStore.load(context))
    }

    @Test
    fun conflictCanAdoptTheExistingRecord() = runBlocking {
        val fixture = conflictFixture("adopt")
        val issue = (
            recoverPendingManagedUpgrade(context, missingReader) as
                ManagedUpgradeRecoveryOutcome.NeedsUserAction
            ).issue

        val resolved = resolvePendingManagedUpgrade(
            context,
            issue.journalSavedAt,
            ManagedUpgradeRecoveryChoice.AdoptExistingRecord,
            missingReader,
            fixture.conflict.id,
        )

        assertTrue(resolved is ManagedUpgradeRecoveryOutcome.Resolved)
        assertNull(ManagedGameStore(context).find(fixture.original.id))
        val adopted = requireNotNull(ManagedGameStore(context).find(fixture.conflict.id))
        assertEquals(fixture.newRoot.absolutePath, adopted.storagePath)
        assertEquals("2.0", adopted.versionName)
        assertEquals(
            WINLATOR_REGISTRATION_MISSING,
            adopted.runnerBindings.filterIsInstance<ManagedRunnerBinding.Winlator>().single().state,
        )
        assertNull(ManagedUpgradePendingStore.load(context))
    }

    @Test
    fun conflictCanUseTheJournaledRecordWithoutDeletingFiles() = runBlocking {
        val fixture = conflictFixture("journal")
        val issue = (
            recoverPendingManagedUpgrade(context, missingReader) as
                ManagedUpgradeRecoveryOutcome.NeedsUserAction
            ).issue

        val resolved = resolvePendingManagedUpgrade(
            context,
            issue.journalSavedAt,
            ManagedUpgradeRecoveryChoice.UseJournaledRecord,
            missingReader,
        )

        assertTrue(resolved is ManagedUpgradeRecoveryOutcome.Resolved)
        assertNull(ManagedGameStore(context).find(fixture.conflict.id))
        val restored = requireNotNull(ManagedGameStore(context).find(fixture.original.id))
        assertEquals(fixture.newRoot.absolutePath, restored.storagePath)
        assertTrue(fixture.newRoot.isDirectory)
        assertNull(ManagedUpgradePendingStore.load(context))
    }

    @Test
    fun conflictCanKeepBothWithAHashVerifiedFolderCopy() = runBlocking {
        val fixture = conflictFixture("both")
        val issue = (
            recoverPendingManagedUpgrade(context, missingReader) as
                ManagedUpgradeRecoveryOutcome.NeedsUserAction
            ).issue

        val resolved = resolvePendingManagedUpgrade(
            context,
            issue.journalSavedAt,
            ManagedUpgradeRecoveryChoice.KeepBoth,
            missingReader,
        )

        assertTrue(resolved is ManagedUpgradeRecoveryOutcome.Resolved)
        val existing = requireNotNull(ManagedGameStore(context).find(fixture.conflict.id))
        val recovered = requireNotNull(ManagedGameStore(context).find(fixture.original.id))
        assertEquals(fixture.newRoot.absolutePath, existing.storagePath)
        assertTrue(existing.storagePath != recovered.storagePath)
        assertTrue(File(recovered.storagePath).isDirectory)
        assertEquals(
            File(fixture.newRoot, "Game.exe").readBytes().toList(),
            File(recovered.storagePath, "Game.exe").readBytes().toList(),
        )
        assertNull(ManagedUpgradePendingStore.load(context))
    }

    @Test
    fun conflictCanArchiveTheTransactionWithoutChangingRecordsOrFiles() = runBlocking {
        val fixture = conflictFixture("archive")
        val issue = (
            recoverPendingManagedUpgrade(context, missingReader) as
                ManagedUpgradeRecoveryOutcome.NeedsUserAction
            ).issue

        val resolved = resolvePendingManagedUpgrade(
            context,
            issue.journalSavedAt,
            ManagedUpgradeRecoveryChoice.ArchiveTransaction,
            missingReader,
        )

        assertTrue(resolved is ManagedUpgradeRecoveryOutcome.Resolved)
        assertEquals(fixture.conflict, ManagedGameStore(context).find(fixture.conflict.id))
        assertTrue(fixture.newRoot.isDirectory)
        assertNull(ManagedUpgradePendingStore.load(context))
    }

    private data class ConflictFixture(
        val original: ManagedGame,
        val conflict: ManagedGame,
        val newRoot: File,
    )

    private suspend fun conflictFixture(name: String): ConflictFixture {
        val oldRoot = gameFolder("old-conflict-$name")
        val newRoot = gameFolder("new-conflict-$name")
        val original = createGame(oldRoot, "Journaled Game")
        val newExecutable = File(newRoot, "Game.exe").apply { writeText("verified-$name") }
        val replacement = original.copy(
            canonicalPath = canonicalManagedGamePath(newRoot.absolutePath),
            storagePath = newRoot.absolutePath,
            storageFolderName = newRoot.name,
            label = "Journaled Game",
            versionName = "2.0",
            defaultRunner = ManagedRunnerKind.Winlator,
            runnerBindings = listOf(
                ManagedRunnerBinding.Winlator(
                    managedId = "deleted-winlator-$name",
                    executablePath = newExecutable.absolutePath,
                ),
            ),
        )
        val state = pendingState(
            phase = ManagedUpgradePhase.WinlatorRequested,
            game = original,
            newRoot = newRoot,
            replacement = replacement,
        ).copy(
            winlator = ManagedUpgradeWinlatorPlan(
                winlatorGameId = "deleted-winlator-$name",
                oldGamePath = oldRoot.absolutePath,
                oldExecutablePath = File(oldRoot, "Game.exe").absolutePath,
                newGamePath = newRoot.absolutePath,
                newExecutablePath = newExecutable.absolutePath,
            ),
        )
        oldRoot.deleteRecursively()
        assertTrue(ManagedGameStore(context).delete(original.id))
        val conflict = createGame(newRoot, "Existing Game")
        ManagedUpgradePendingStore.save(context, state)
        return ConflictFixture(original, conflict, newRoot)
    }

    private fun gameFolder(name: String): File =
        File(root, name).apply {
            mkdirs()
            File(this, "Game.sh").writeText("#!/bin/sh")
        }

    private suspend fun createGame(
        folder: File,
        label: String = "Recovery Game",
    ): ManagedGame {
        val game = ManagedGameStore(context).create(
            ManagedGameDraft(
                storagePath = folder.absolutePath,
                storageFolderName = folder.name,
                label = label,
                versionName = "1.0",
                defaultRunner = ManagedRunnerKind.JoiPlay,
                runnerBindings = listOf(
                    ManagedRunnerBinding.JoiPlay(type = "renpy", execFile = "Game.sh"),
                ),
            ),
        )
        createdIds += game.id
        return game
    }

    private fun pendingState(
        phase: ManagedUpgradePhase,
        game: ManagedGame,
        newRoot: File,
        replacement: ManagedGame,
        sourceArchive: File? = null,
        deleteSourceArchive: Boolean = false,
        saveItemsCopied: Int = 0,
    ) = ManagedUpgradePendingState(
        phase = phase,
        managedGameId = game.id,
        label = game.label,
        oldRootPath = game.storagePath,
        oldCanonicalPath = game.canonicalPath,
        newRootPath = newRoot.absolutePath,
        newCanonicalPath = canonicalManagedGamePath(newRoot.absolutePath),
        sourceArchivePath = sourceArchive?.absolutePath,
        deleteSourceArchive = deleteSourceArchive,
        saveItemsCopied = saveItemsCopied,
        originalGame = game,
        replacementGame = replacement,
    )
}
