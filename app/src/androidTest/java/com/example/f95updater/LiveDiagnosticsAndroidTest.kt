package com.example.f95updater

import android.content.Context
import android.os.Environment
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class LiveDiagnosticsAndroidTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val target: File
        get() = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS),
            "AdultGameManager/logs/current.txt",
        )

    @After
    fun tearDown() {
        AppLog.setLiveMirrorEnabled(context, false)
    }

    @Test
    fun enabledMirrorIsReadableRedactedAndRemovedWhenDisabled() {
        assertTrue(Environment.isExternalStorageManager())
        AppLog.init(context)
        assertTrue(AppLog.setLiveMirrorEnabled(context, true).isSuccess)
        val marker = "live-diagnostic-${System.nanoTime()}"
        AppLog.i("LiveTest", "$marker https://example.test/?sig=private-value")

        val deadline = System.currentTimeMillis() + 5_000L
        while ((!target.isFile || !target.readText().contains(marker)) &&
            System.currentTimeMillis() < deadline
        ) {
            Thread.sleep(50L)
        }

        assertTrue(target.isFile)
        val content = target.readText()
        assertTrue(content.contains(marker))
        assertTrue(content.contains("sig=[redacted]"))
        assertFalse(content.contains("private-value"))

        repeat(100) { AppLog.i("LiveTest", "queued-$it") }
        assertTrue(AppLog.setLiveMirrorEnabled(context, false).isSuccess)
        Thread.sleep(1_500L)
        assertFalse(target.exists())
    }
}
