package com.example.f95updater

import org.junit.Assert.assertEquals
import org.junit.Test
import org.json.JSONObject
import java.nio.file.Files

class JoiPlayLaunchTargetTest {
    @Test
    fun discoveredNestedRpgMakerMzUsesDetectedGameDirectory() {
        withGameRoot { root ->
            val game = root.resolve("Game").apply { mkdir() }
            game.resolve("Game.exe").writeText("exe")
            game.resolve("index.html").writeText("<html></html>")
            game.resolve("package.json").writeText("{}")
            game.resolve("js").mkdir()
            game.resolve("js/rmmz_core.js").writeText("mz")

            val inspection = ManagedGameDiscovery.inspect(
                root = root,
                joiPlayAvailable = true,
                winlatorAvailable = true,
                kirikiroidAvailable = false,
            )
            val binding = inspection.candidates
                .single { it.kind == ManagedRunnerKind.JoiPlay }
                .binding as ManagedRunnerBinding.JoiPlay
            val target = JoiPlayLauncher.resolveLaunchTarget(
                binding.type,
                root.absolutePath,
                binding.execFile,
            )

            assertEquals("rpgmmz", binding.type)
            assertEquals("Game/Game.exe", binding.execFile)
            assertEquals(game.canonicalPath, target.folder)
            assertEquals("Game.exe", target.execFile)

            val payload = JSONObject(
                JoiPlayLauncher.gamePayload("Nested MZ", "managed-id", binding.type, target),
            )
            assertEquals(game.canonicalPath, payload.getString("folder"))
            assertEquals("Game.exe", payload.getString("execFile"))
            assertEquals("rpgmmz", payload.getString("type"))
        }
    }

    @Test
    fun nestedRpgMakerMzUsesEntryFileDirectory() {
        withGameRoot { root ->
            val game = root.resolve("Game").apply { mkdir() }
            game.resolve("index.html").writeText("<html></html>")

            val target = JoiPlayLauncher.resolveLaunchTarget(
                engine = "rpgmmz",
                folder = root.absolutePath,
                execFile = "Game/index.html",
            )

            assertEquals(game.canonicalPath, target.folder)
            assertEquals("index.html", target.execFile)
        }
    }

    @Test
    fun nestedRpgMakerMvUsesExecutableDirectory() {
        withGameRoot { root ->
            val game = root.resolve("Game").apply { mkdir() }
            game.resolve("Game.exe").writeText("exe")

            val target = JoiPlayLauncher.resolveLaunchTarget(
                engine = "rpgmmv",
                folder = root.absolutePath,
                execFile = "Game/Game.exe",
            )

            assertEquals(game.canonicalPath, target.folder)
            assertEquals("Game.exe", target.execFile)
        }
    }

    @Test
    fun rootLevelRpgMakerEntryKeepsRoot() {
        withGameRoot { root ->
            root.resolve("Game.exe").writeText("exe")

            val target = JoiPlayLauncher.resolveLaunchTarget(
                engine = "rpgmmv",
                folder = root.absolutePath,
                execFile = "Game.exe",
            )

            assertEquals(root.canonicalPath, target.folder)
            assertEquals("Game.exe", target.execFile)
        }
    }

    @Test
    fun nonRpgMakerEngineKeepsManagedRootAndRelativeEntry() {
        withGameRoot { root ->
            root.resolve("web").mkdir()
            root.resolve("web/index.html").writeText("<html></html>")

            val target = JoiPlayLauncher.resolveLaunchTarget(
                engine = "html",
                folder = root.absolutePath,
                execFile = "web/index.html",
            )

            assertEquals(root.absolutePath, target.folder)
            assertEquals("web/index.html", target.execFile)
        }
    }

    @Test
    fun missingOrOutsideEntryDoesNotChangeRuntimeRoot() {
        withGameRoot { root ->
            val outside = Files.createTempFile("joiplay-outside", ".exe").toFile()
            try {
                assertEquals(
                    JoiPlayLauncher.LaunchTarget(root.absolutePath, "missing/Game.exe"),
                    JoiPlayLauncher.resolveLaunchTarget("rpgmmv", root.absolutePath, "missing/Game.exe"),
                )
                assertEquals(
                    JoiPlayLauncher.LaunchTarget(root.absolutePath, outside.absolutePath),
                    JoiPlayLauncher.resolveLaunchTarget("rpgmmv", root.absolutePath, outside.absolutePath),
                )
            } finally {
                outside.delete()
            }
        }
    }

    private fun withGameRoot(block: (java.io.File) -> Unit) {
        val root = Files.createTempDirectory("joiplay-target").toFile()
        try {
            block(root)
        } finally {
            root.deleteRecursively()
        }
    }
}
