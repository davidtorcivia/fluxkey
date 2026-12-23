package dev.fluxkey.ime

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.os.Parcel
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowActivityManager.ApplicationExitInfoBuilder
import java.io.ByteArrayOutputStream
import java.io.File

@RunWith(RobolectricTestRunner::class)
class CrashReportTest {
    private val app: Application = RuntimeEnvironment.getApplication()

    /** Stands for anything the user typed. */
    private val secret = "hunter2"

    // ---- Exceptions ----

    @Test fun `a stack says where and not what`() {
        val quoting = listOf(
            runCatching { secret.toInt() },
            runCatching { JSONObject("{\"a\": $secret") },
            runCatching { error("no key for $secret") },
        ).map { it.exceptionOrNull()!! }
        for (e in quoting + quoting.map { RuntimeException(it) } + quoting.map { NullPointerException("x").initCause(it) }) {
            assertTrue("$e", secret in generateSequence(e) { it.cause }.joinToString { "${it.message}" })
            val stack = CrashReport.stackOf(e)
            assertFalse(stack, secret in stack)
            assertTrue(stack, "CrashReportTest" in stack)
        }
        assertTrue("Caused by: java.lang.NumberFormatException\n" in CrashReport.stackOf(RuntimeException(quoting[0])))
    }

    @Test fun `the messages the runtime makes up are kept`() {
        val index = runCatching { intArrayOf(1, 2)[Integer.parseInt("5")] }.exceptionOrNull()!!
        assertTrue(CrashReport.stackOf(index), ": ${index.message}\n" in CrashReport.stackOf(index))
        // Android hands the exception of another app on under the same name.
        val foreign = NullPointerException("no $secret").apply {
            stackTrace = arrayOf(StackTraceElement(Parcel::class.java.name, "createExceptionOrNull", "Parcel.java", 3015))
        }
        assertFalse(secret in CrashReport.stackOf(foreign))
    }

    @Test fun `an uncaught exception is written down and passed on`() {
        val system = Thread.getDefaultUncaughtExceptionHandler()
        try {
            var passedOn: Throwable? = null
            Thread.setDefaultUncaughtExceptionHandler { _, e -> passedOn = e }
            FluxKeyApp().apply { attach() }.onCreate()
            val e = IllegalStateException(secret)
            Thread.getDefaultUncaughtExceptionHandler()!!.uncaughtException(Thread.currentThread(), e)
            assertEquals(e, passedOn)
            val report = CrashReport.text(app)
            assertTrue(report, "java.lang.IllegalStateException\n    at dev.fluxkey.ime.CrashReportTest" in report)
            assertFalse(report, secret in report)
            assertTrue(CrashReport.isDue(app))
            CrashReport.saved(app)
            assertFalse(CrashReport.isDue(app))
            // Even if it cannot be written down.
            File(app.filesDir, "crash_stack.txt").run { delete(); mkdirs() }
            passedOn = null
            Thread.getDefaultUncaughtExceptionHandler()!!.uncaughtException(Thread.currentThread(), e)
            assertEquals(e, passedOn)
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(system)
        }
    }

    private fun FluxKeyApp.attach() = android.content.ContextWrapper::class.java
        .getDeclaredMethod("attachBaseContext", android.content.Context::class.java).apply { isAccessible = true }.invoke(this, app)

    // ---- Panics ----

    @Test fun `panics add up over processes until they are reported`() {
        fun stats(n: Int) = EngineStats(0, 0, 0, false, 0, 0f, n, "fluxkey-core/src/engine.rs:$n")
        fun newProcess() = CrashReport::class.java.getDeclaredField("panicsSeen").apply { isAccessible = true }.set(CrashReport, 0)
        newProcess()
        CrashReport.notePanics(app, stats(0))
        assertFalse(CrashReport.isDue(app))
        CrashReport.notePanics(app, stats(2))
        CrashReport.notePanics(app, stats(2))
        newProcess()
        CrashReport.notePanics(app, stats(1))
        assertTrue(CrashReport.isDue(app))
        assertTrue(CrashReport.text(app), Regex("Engine panics: 3, last .* at fluxkey-core/src/engine.rs:1\n").containsMatchIn(CrashReport.text(app)))
        CrashReport.saved(app)
        assertFalse(CrashReport.isDue(app))
        assertTrue("Engine panics: 0\n" in CrashReport.text(app))
        newProcess()
    }

    // ---- The native trace ----

    /** Writes `tombstone.proto`. */
    private class Proto {
        val out = ByteArrayOutputStream()
        private fun varint(value: Long) {
            var v = value
            while (v ushr 7 != 0L) {
                out.write((v and 0x7F or 0x80).toInt())
                v = v ushr 7
            }
            out.write(v.toInt())
        }
        fun put(field: Int, value: Long) = apply { varint(field * 8L); varint(value) }
        fun put(field: Int, value: ByteArray) = apply { varint(field * 8L + 2); varint(value.size.toLong()); out.write(value) }
        fun put(field: Int, value: String) = put(field, value.toByteArray())
        fun put(field: Int, value: Proto) = put(field, value.out.toByteArray())
    }

    private fun thread(id: Long, name: String, vararg frames: Proto) = Proto().put(1, id).put(
        2,
        Proto().put(1, id).put(2, name)
            .put(3, Proto().put(1, "x0").put(2, 0x3272_6574_6E75_68L))
            .put(5, Proto().put(1, "x1").put(4, secret))
            .apply { frames.forEach { put(4, it) } },
    )

    private val lib = "/data/app/~~a==/dev.fluxkey.ime-b==/base.apk!libfluxkey.so"

    private fun tombstone(abort: String, address: Long = 0x3272_6574_6E75_68L) = Proto()
        .put(5, 100).put(6, 102).put(9, secret).put(14, abort)
        .put(10, Proto().put(1, 6).put(2, "SIGABRT").put(3, -6).put(4, "SI_TKILL").put(8, 1).put(9, address))
        .put(15, Proto().put(1, "null pointer dereference"))
        .put(16, thread(101, "RenderThread", Proto().put(1, 0x10).put(6, "/system/lib64/libhwui.so")))
        .put(16, thread(103, "pool-1", Proto().put(1, 0x20).put(6, lib)))
        .put(
            16,
            thread(
                102, "model",
                Proto().put(1, 0x5e8d4).put(4, "abort").put(5, 164).put(6, "/apex/libc.so").put(8, "0a1b"),
                Proto().put(1, 0x1234).put(6, lib).put(7, 0x4000),
            ),
        )
        .put(18, Proto().put(1, "main").put(2, Proto().put(6, secret)))
        .out.toByteArray()

    @Test fun `a native trace is reduced to its frames`() {
        val trace = CrashReport.nativeTrace(tombstone("JNI DETECTED ERROR IN APPLICATION: input is not valid Modified UTF-8: '$secret'"))
        assertFalse(trace, secret in trace)
        assertFalse(trace, "32726574" in trace)
        assertTrue(trace, "signal 6 (SIGABRT), code -6 (SI_TKILL)\nAbort message: 'left out'\nCause: null pointer dereference\n" in trace)
        assertTrue(
            trace,
            "tid: 102, name: model, crashed\n" +
                "    #00 pc 000000000005e8d4  /apex/libc.so (abort+164) (BuildId: 0a1b)\n" +
                "    #01 pc 0000000000001234  $lib (offset 0x4000)\n" in trace,
        )
        assertTrue("our other thread", "tid: 103, name: pool-1\n" in trace)
        assertFalse("RenderThread" in trace)
        val fortify = CrashReport.nativeTrace(tombstone("FORTIFY: pthread_mutex_lock called on a destroyed mutex\n$secret", address = 0x10))
        assertTrue(fortify, "fault addr 0x10\nAbort message: 'FORTIFY: pthread_mutex_lock called on a destroyed mutex'\n" in fortify)
        assertFalse(secret in fortify)
    }

    @Test fun `a damaged trace does not cost the rest of the report`() {
        val whole = tombstone("x")
        val manager = shadowOf(app.getSystemService(ActivityManager::class.java))
        for (bytes in listOf(whole.copyOf(whole.size / 2), ByteArray(0), secret.repeat(9).toByteArray(), ByteArray(99) { -1 })) {
            manager.addApplicationExitInfo(
                ApplicationExitInfoBuilder.newBuilder().setReason(ApplicationExitInfo.REASON_CRASH_NATIVE).setStatus(6)
                    .setTimestamp(System.currentTimeMillis()).setDescription(secret).setTraceInputStream(bytes.inputStream()).build(),
            )
            val report = CrashReport.text(app)
            assertTrue(report, "native crash, status 6" in report)
            assertTrue(report, "Engine panics" in report)
            assertFalse(report, secret in report)
        }
        assertFalse(CrashReport.text(app).contains('\u0000'))
    }
}
