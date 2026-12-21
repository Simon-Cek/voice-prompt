package io.github.simoncek.voiceprompt.stt

import com.intellij.openapi.util.SystemInfo
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.attribute.PosixFilePermission
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Before
import org.junit.Test

/**
 * Review N9 on the transcribe.cpp path: a CONFIRMED GPU failure — a `--backend vulkan` run failed
 * and the `--backend cpu` run of the same utterance succeeded — is remembered per model, so the
 * NEXT call starts on the CPU directly. A failure that survives the CPU retry is not the GPU's
 * fault: no blacklist, the error goes up, and the next call still tries the GPU.
 *
 * Driven with a fake CLI (a POSIX shell script standing in for transcribe-cli) that records each
 * invocation's `--backend` value in `calllog` and writes its transcript to the `-o` file the
 * engine passes (the engine reads the transcript from that file, not stdout); the tests assert
 * exactly which backend runs happened.
 */
class TranscribeCliGpuBlacklistTest {

    private var dir: Path? = null
    private var wav: File? = null

    /** Distinct models so one test's blacklist entry can never shadow another test's. */
    private val modelA = Paths.get("/models/gguf-nemotron-q4_k_m.gguf")
    private val modelB = Paths.get("/models/gguf-nemotron-q8_0.gguf")

    private val key = GpuHealth.processingKey("AUTOMATIC", 0)
    private val keyChanged = GpuHealth.processingKey("AUTOMATIC", 4)

    @Before
    fun setUp() {
        Assume.assumeFalse("the fake CLI needs a POSIX shell", SystemInfo.isWindows)
        val d = Files.createTempDirectory("vp-transcribe-blacklist-test")
        d.toFile().deleteOnExit()
        dir = d
        val w = File(d.toFile(), "recording.wav")
        w.writeBytes(byteArrayOf(1, 2, 3, 4))
        w.deleteOnExit()
        wav = w
        GpuHealth.clearForTest()
    }

    @After
    fun tearDown() {
        GpuHealth.clearForTest()
        dir?.toFile()?.deleteRecursively()
    }

    /**
     * A transcribe-cli stand-in. `gpuFailsFor` names the model whose GPU (`--backend vulkan`) run
     * fails (`""` = every model's GPU run fails): it exits 3 on that GPU run and answers on the
     * CPU. Every invocation appends its `--backend` value to `calllog` (the engine's working
     * directory is the script's parent) and writes its transcript to the `-o` file. Shell
     * variables are spliced via [D] so the template stays plain.
     */
    private fun fakeCli(gpuFailsFor: String): Path {
        val D = '$'
        val gpuBranch = if (gpuFailsFor.isEmpty()) {
            """
                if [ "${D}backend" = "vulkan" ]; then
                  echo "ggml_vulkan: no device found" >&2
                  exit 3
                fi
                emit "cpu says hi"
            """.trimIndent()
        } else {
            """
                if [ "${D}backend" = "vulkan" ]; then
                  case "${D}model" in
                    *$gpuFailsFor*) echo "ggml_vulkan: no device found" >&2; exit 3;;
                  esac
                  emit "vulkan says hi"
                else
                  emit "cpu says hi"
                fi
            """.trimIndent()
        }
        val script = dir!!.resolve("transcribe-cli")
        Files.writeString(
            script,
            """
                #!/bin/sh
                backend=""
                model=""
                outfile=""
                prev=""
                for a in "${D}@"; do
                  [ "${D}prev" = "--backend" ] && backend="${D}a"
                  [ "${D}prev" = "-m" ] && model="${D}a"
                  [ "${D}prev" = "-o" ] && outfile="${D}a"
                  prev="${D}a"
                done
                echo "backend=${D}backend" >> calllog
                emit() {
                  [ -n "${D}outfile" ] && echo "${D}1" > "${D}outfile"
                  echo "text: ${D}1"
                }
                $gpuBranch
            """.trimIndent(),
        )
        val perms = Files.getPosixFilePermissions(script)
        perms.add(PosixFilePermission.OWNER_EXECUTE)
        perms.add(PosixFilePermission.GROUP_EXECUTE)
        perms.add(PosixFilePermission.OTHERS_EXECUTE)
        Files.setPosixFilePermissions(script, perms)
        return script
    }

    private fun calllogLines(): List<String> = Files.readAllLines(dir!!.resolve("calllog"))

    private fun transcribe(cli: Path, model: Path, useGpu: Boolean, processingKey: String): String =
        TranscribeCliEngine().transcribeWithCli(cli, wav!!, model, "en", 10_000, useGpu, 0, null, processingKey)

    @Test
    fun `a confirmed gpu failure blacklists the model so the next call starts on the cpu`() {
        val cli = fakeCli(gpuFailsFor = "")
        assertEquals("the CPU retry's answer must be returned", "cpu says hi", transcribe(cli, modelA, true, key))
        assertTrue("a confirmed GPU failure must blacklist the model", GpuHealth.isBlacklisted(modelA, key))
        assertEquals(
            "first call: the failed GPU run, then the CPU retry",
            listOf("backend=vulkan", "backend=cpu"),
            calllogLines(),
        )

        assertEquals("cpu says hi", transcribe(cli, modelA, true, key))
        assertEquals(
            "the next call must use --backend cpu on its FIRST attempt — no GPU run at all",
            listOf("backend=vulkan", "backend=cpu", "backend=cpu"),
            calllogLines(),
        )
    }

    @Test
    fun `another model is not blacklisted`() {
        val cli = fakeCli(gpuFailsFor = "q4_k_m")
        assertEquals("the CPU retry answers for modelA", "cpu says hi", transcribe(cli, modelA, true, key))
        assertTrue("modelA has a confirmed failure", GpuHealth.isBlacklisted(modelA, key))

        // modelB has no confirmed failure: its first attempt is still the GPU one (which works).
        assertEquals("the GPU answers for modelB", "vulkan says hi", transcribe(cli, modelB, true, key))
        assertFalse("modelB has no confirmed failure", GpuHealth.isBlacklisted(modelB, key))
    }

    @Test
    fun `a failure that survives the cpu retry blacklists nothing and retries the gpu again`() {
        val cli = dir!!.resolve("transcribe-cli")
        val D = '$'
        Files.writeString(
            cli,
            """
                #!/bin/sh
                backend=""
                for a in "${D}@"; do [ "${D}prev" = "--backend" ] && backend="${D}a"; prev="${D}a"; done
                echo "backend=${D}backend" >> calllog
                echo "boom on both" >&2
                exit 7
            """.trimIndent(),
        )
        val perms = Files.getPosixFilePermissions(cli)
        perms.add(PosixFilePermission.OWNER_EXECUTE)
        perms.add(PosixFilePermission.GROUP_EXECUTE)
        perms.add(PosixFilePermission.OTHERS_EXECUTE)
        Files.setPosixFilePermissions(cli, perms)

        try {
            transcribe(cli, modelA, true, key)
            error("expected the GPU+CPU failures to throw")
        } catch (t: TranscribeCliEngine.TranscriptionException) {
            assertTrue("the error must name the GPU failure: ${t.message}", t.message!!.contains("GPU (exit 7)"))
        }
        assertFalse("a failure on both backends is not a GPU problem", GpuHealth.isBlacklisted(modelA, key))

        // The next call must still try the GPU first (no blacklist to skip it).
        try {
            transcribe(cli, modelA, true, key)
            error("expected the GPU+CPU failures to throw again")
        } catch (t: TranscribeCliEngine.TranscriptionException) {
            assertTrue(t.message!!.contains("GPU (exit 7)"))
        }
        assertEquals(
            "two calls, each GPU-then-CPU — nothing remembered, nothing skipped",
            listOf("backend=vulkan", "backend=cpu", "backend=vulkan", "backend=cpu"),
            calllogLines(),
        )
    }

    @Test
    fun `a changed processing setting clears the blacklist`() {
        val cli = fakeCli(gpuFailsFor = "")
        assertEquals("the CPU retry answers", "cpu says hi", transcribe(cli, modelA, true, key))
        assertTrue("blacklisted under the original settings", GpuHealth.isBlacklisted(modelA, key))

        // The user changes the thread count: the GPU must be tried again for the same model…
        assertEquals("…and the CPU answers again", "cpu says hi", transcribe(cli, modelA, true, keyChanged))
        assertTrue("the failure is confirmed again under the NEW settings", GpuHealth.isBlacklisted(modelA, keyChanged))
        assertFalse("the old settings key is no longer active", GpuHealth.isBlacklisted(modelA, key))
        assertEquals(
            "both calls tried the GPU first",
            listOf("backend=vulkan", "backend=cpu", "backend=vulkan", "backend=cpu"),
            calllogLines(),
        )
    }
}