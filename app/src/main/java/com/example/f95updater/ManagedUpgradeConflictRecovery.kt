package com.example.f95updater

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID

data class ManagedUpgradeRecoveryProgress(
    val message: String,
    val copiedBytes: Long = 0L,
    val totalBytes: Long = 0L,
)

internal suspend fun archiveManagedUpgradeRecovery(
    context: Context,
    state: ManagedUpgradePendingState,
    conflicts: List<ManagedGame>,
): String {
    val appContext = context.applicationContext
    val autoBackup = AutoBackupManager.writeBackup(
        appContext,
        MappingRepository(appContext),
        "v${BuildConfig.VERSION_CODE}",
    )
    return ManagedUpgradePendingStore.archive(appContext, state, conflicts, autoBackup)
}

internal fun markReplacementWinlatorMissing(game: ManagedGame): ManagedGame =
    validateManagedGame(
        game.copy(
            runnerBindings = game.runnerBindings.map {
                if (it is ManagedRunnerBinding.Winlator) {
                    markWinlatorRegistrationMissing(it)
                } else {
                    it
                }
            },
        ),
    )

internal fun recoveryGameAt(
    game: ManagedGame,
    sourceRoot: File,
    targetRoot: File,
): ManagedGame {
    val sourcePath = sourceRoot.canonicalFile
    val targetPath = targetRoot.canonicalFile
    fun rebase(path: String?): String? {
        val raw = path?.takeIf { it.isNotBlank() } ?: return path
        val candidate = runCatching { File(raw).canonicalFile }.getOrNull() ?: return path
        if (!candidate.toPath().startsWith(sourcePath.toPath())) return path
        val relative = sourcePath.toPath().relativize(candidate.toPath())
        return targetPath.toPath().resolve(relative).toFile().absolutePath
    }
    return validateManagedGame(
        game.copy(
            canonicalPath = canonicalManagedGamePath(targetPath.absolutePath),
            storagePath = targetPath.absolutePath,
            storageFolderName = targetPath.name,
            runnerBindings = game.runnerBindings.map { binding ->
                if (binding is ManagedRunnerBinding.Winlator) {
                    binding.copy(executablePath = rebase(binding.executablePath))
                } else {
                    binding
                }
            },
        ),
    )
}

internal suspend fun copyManagedUpgradeFolder(
    source: File,
    onProgress: (ManagedUpgradeRecoveryProgress) -> Unit,
): File = withContext(Dispatchers.IO) {
    require(source.isDirectory) { "The upgraded folder no longer exists." }
    val parent = requireNotNull(source.parentFile) { "The upgraded folder has no writable parent." }
    val files = source.walkTopDown().filter { it.isFile }.toList()
    val totalBytes = files.sumOf { it.length() }
    val required = totalBytes + 64L * 1024L * 1024L
    if (parent.usableSpace in 1 until required) {
        throw IOException(
            "Keeping both needs $required bytes, but only ${parent.usableSpace} bytes are free.",
        )
    }
    var target = File(parent, "recovered_${source.name}")
    var suffix = 2
    while (target.exists()) {
        target = File(parent, "recovered_${source.name}_$suffix")
        suffix++
    }
    val staging = File(parent, ".agm-recovery-${UUID.randomUUID()}.part")
    var copiedBytes = 0L
    var lastReported = 0L
    val expectedHashes = mutableMapOf<String, String>()
    try {
        require(staging.mkdirs()) { "Could not create the recovery staging folder." }
        onProgress(ManagedUpgradeRecoveryProgress("Copying upgraded folder", 0L, totalBytes))
        source.walkTopDown().forEach { entry ->
            val relative = entry.relativeTo(source)
            val destination = File(staging, relative.path)
            if (entry.isDirectory) {
                require(destination.isDirectory || destination.mkdirs()) {
                    "Could not create ${destination.absolutePath}."
                }
            } else {
                destination.parentFile?.mkdirs()
                val digest = MessageDigest.getInstance("SHA-256")
                entry.inputStream().use { input ->
                    destination.outputStream().use { output ->
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                            digest.update(buffer, 0, read)
                            copiedBytes += read
                            if (copiedBytes - lastReported >= 64L * 1024L * 1024L) {
                                lastReported = copiedBytes
                                onProgress(
                                    ManagedUpgradeRecoveryProgress(
                                        "Copying upgraded folder",
                                        copiedBytes,
                                        totalBytes,
                                    ),
                                )
                            }
                        }
                    }
                }
                expectedHashes[relative.invariantSeparatorsPath] = digest.digest().toHex()
            }
        }
        val copiedFiles = staging.walkTopDown().filter { it.isFile }.toList()
        require(copiedFiles.size == files.size) { "The recovery copy has the wrong file count." }
        onProgress(ManagedUpgradeRecoveryProgress("Verifying recovery copy", totalBytes, totalBytes))
        copiedFiles.forEach { copied ->
            val relative = copied.relativeTo(staging).invariantSeparatorsPath
            require(expectedHashes[relative] == copied.sha256()) {
                "The recovery copy failed verification for $relative."
            }
        }
        require(staging.renameTo(target)) { "Could not finalize the recovery folder." }
        onProgress(ManagedUpgradeRecoveryProgress("Recovery copy verified", totalBytes, totalBytes))
        target
    } catch (error: Throwable) {
        staging.deleteRecursively()
        throw error
    }
}

private fun File.sha256(): String {
    val digest = MessageDigest.getInstance("SHA-256")
    inputStream().use { input ->
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
    }
    return digest.digest().toHex()
}

private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }
