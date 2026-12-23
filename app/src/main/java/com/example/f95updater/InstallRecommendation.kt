package com.example.f95updater

/**
 * Pure, Android-free heuristics that guess a game's engine from the file names present in an
 * extracted folder (or archive listing) and recommend whether it should run under Winlator (Wine)
 * or JoiPlay (native interpreters). Mirrors the engine->runner map agreed with the Winlator Secure
 * (PC_Emulator) session. Advisory only — the caller owns the final routing decision.
 */
object InstallRecommendation {

    enum class GameEngine {
        RENPY,
        RPGM_RGSS,   // RPG Maker XP/VX/VX Ace (RGSS runtime)
        RPGM_MV_MZ,  // RPG Maker MV/MZ (NW.js)
        WOLF_RPG,
        KIRIKIRI,
        UNITY,
        UNREAL,
        HTML,
        NATIVE_OR_UNKNOWN,
    }

    enum class Runner { Winlator, JoiPlay, Kirikiroid }

    enum class Confidence { High, Medium, Low }

    data class RunnerAdvice(
        val engine: GameEngine,
        val recommended: Runner,
        /** True when JoiPlay's native interpreters can actually run this engine. */
        val joiPlayCapable: Boolean,
        val confidence: Confidence,
        val reasons: List<String>,
        /** True when the Kirikiroid2 emulator can run this engine (KiriKiri/KAG/TJS2/XP3). */
        val kirikiroidCapable: Boolean = false,
    )

    /** JoiPlay ships interpreters for these engines; everything else must use Winlator/Wine. */
    private val joiPlayCapableEngines = setOf(
        GameEngine.RENPY,
        GameEngine.RPGM_RGSS,
        GameEngine.RPGM_MV_MZ,
        GameEngine.HTML,
    )

    /** Kirikiroid2 runs the KiriKiri/KirikiriZ (TVP) engine natively (KAG3/TJS2/XP3). */
    private val kirikiroidCapableEngines = setOf(
        GameEngine.KIRIKIRI,
    )
    private val rgssArchiveExtensions = setOf("rgssad", "rgss2a", "rgss3a")

    fun analyze(relativePaths: List<String>): RunnerAdvice = analyze(relativePaths.asSequence())

    fun analyze(relativePaths: Sequence<String>): RunnerAdvice {
        var renpy = false
        var rpgMakerMvMz = false
        var rpgMakerRgss = false
        var wolfData = false
        var wolfConfig = false
        var wolfGame = false
        var kirikiri = false
        var unity = false
        var unreal = false
        var html = false
        var executable = false
        relativePaths.forEach { raw ->
            val path = raw.replace('\\', '/').trim().trimStart('/').lowercase()
            if (path.isBlank()) return@forEach
            val name = path.substringAfterLast('/')
            val extension = name.substringAfterLast('.', "")
            renpy = renpy ||
                path.contains("renpy/") ||
                extension == "rpa" ||
                extension == "rpyc" ||
                extension == "rpy"
            rpgMakerMvMz = rpgMakerMvMz ||
                path.contains("www/") ||
                name == "package.json" ||
                name == "nw.dll"
            rpgMakerRgss = rpgMakerRgss ||
                extension in rgssArchiveExtensions ||
                (name.startsWith("rgss") && extension == "dll")
            wolfData = wolfData || name == "data.wolf" || name == "guruguru.dll"
            wolfConfig = wolfConfig || name == "config.exe"
            wolfGame = wolfGame || name == "game.exe"
            kirikiri = kirikiri || extension == "xp3"
            unity = unity || name == "unityplayer.dll" || path.contains("_data/")
            unreal = unreal ||
                path.contains("engine/binaries") ||
                name.endsWith("-win64-shipping.exe") ||
                extension == "pak"
            html = html || extension == "html" || extension == "htm"
            executable = executable || extension == "exe"
        }

        val engine = when {
            renpy -> GameEngine.RENPY
            rpgMakerMvMz -> GameEngine.RPGM_MV_MZ
            rpgMakerRgss -> GameEngine.RPGM_RGSS
            wolfData || wolfConfig && wolfGame -> GameEngine.WOLF_RPG
            kirikiri -> GameEngine.KIRIKIRI
            unity -> GameEngine.UNITY
            unreal -> GameEngine.UNREAL
            html && !executable -> GameEngine.HTML
            else -> GameEngine.NATIVE_OR_UNKNOWN
        }

        return adviceFor(engine)
    }

    fun adviceFor(engine: GameEngine): RunnerAdvice {
        val joiCapable = engine in joiPlayCapableEngines
        return when (engine) {
            GameEngine.RENPY -> RunnerAdvice(
                engine, Runner.JoiPlay, true, Confidence.High,
                listOf("Ren'Py runs natively in JoiPlay with better performance than Wine."),
            )
            GameEngine.RPGM_RGSS -> RunnerAdvice(
                engine, Runner.JoiPlay, true, Confidence.High,
                listOf(
                    "RPG Maker XP/VX/VX Ace runs natively in JoiPlay.",
                    "Under Winlator, RGSS games can hit a Wine DirectSound/mmdevapi audio deadlock.",
                ),
            )
            GameEngine.RPGM_MV_MZ -> RunnerAdvice(
                engine, Runner.JoiPlay, true, Confidence.Medium,
                listOf("RPG Maker MV/MZ runs in JoiPlay; Winlator also works but is heavier."),
            )
            GameEngine.HTML -> RunnerAdvice(
                engine, Runner.JoiPlay, true, Confidence.Medium,
                listOf("HTML games run in JoiPlay's browser engine."),
            )
            GameEngine.WOLF_RPG -> RunnerAdvice(
                engine, Runner.Winlator, false, Confidence.Medium,
                listOf("Wolf RPG is a native Windows engine; use Winlator."),
            )
            GameEngine.KIRIKIRI -> RunnerAdvice(
                engine, Runner.Kirikiroid, false, Confidence.Medium,
                listOf(
                    "KiriKiri/KAG (.xp3) games run natively in the Kirikiroid2 emulator.",
                    "Encrypted XP3 or plugin-heavy (win32 .tpm/.dll) titles may need Winlator instead.",
                ),
            )
            GameEngine.UNITY -> RunnerAdvice(
                engine, Runner.Winlator, false, Confidence.High,
                listOf("Unity Windows builds require Winlator (Wine); JoiPlay can't run them."),
            )
            GameEngine.UNREAL -> RunnerAdvice(
                engine, Runner.Winlator, false, Confidence.High,
                listOf("Unreal Engine Windows builds require Winlator (Wine)."),
            )
            GameEngine.NATIVE_OR_UNKNOWN -> RunnerAdvice(
                engine, Runner.Winlator, false, Confidence.Low,
                listOf("Couldn't detect a JoiPlay-compatible engine; a native Windows game needs Winlator."),
            )
        }.copy(
            joiPlayCapable = joiCapable,
            kirikiroidCapable = engine in kirikiroidCapableEngines,
        )
    }
}
