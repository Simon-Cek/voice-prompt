package io.github.simoncek.voiceprompt.stt

import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.testFramework.LightPlatformTestCase
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Phase-3 tests for the Nemotron model pipeline. Two groups:
 *  - the Nemotron-specific wiring (catalog, pinned-commit URL, `nemotron/SHA256SUMS` manifest,
 *    `gguf-<id>.gguf` naming, service routing) — asserted against the REAL bundled manifest;
 *  - the download core (fresh/resume/fail-closed/mismatch/stale-part) against a local Range
 *    server, mirroring [ModelDownloadTest] but for the GGUF naming — the hardened path is a mirror
 *    of ModelManager's, so a focused subset proves the Nemotron wiring around it.
 */
class NemotronModelManagerTest : LightPlatformTestCase() {

    private var dir: Path? = null
    private var server: RangeServer? = null

    override fun setUp() {
        super.setUp()
        val d = Files.createTempDirectory("vp-nemotron-download-test")
        d.toFile().deleteOnExit()
        dir = d
        NemotronModelManager.modelsDirForTest = { d }
    }

    override fun tearDown() {
        try {
            NemotronModelManager.modelsDirForTest = null
            NemotronModelManager.urlForTest = null
            NemotronModelManager.sha256ForTest = null
            server?.close()
            server = null
        } finally {
            dir?.toFile()?.deleteRecursively()
            dir = null
            super.tearDown()
        }
    }

    private fun startServer(payload: ByteArray): RangeServer {
        val s = RangeServer(payload)
        server = s
        NemotronModelManager.urlForTest = { "http://127.0.0.1:${s.port}/nemotron.gguf" }
        return s
    }

    private fun sha256Of(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256")
        return digest.digest(bytes).joinToString("") { "%02x".format(it) }
    }

    private fun downloadInThread(modelId: String, indicator: ProgressIndicator): Path {
        val executor = Executors.newSingleThreadExecutor()
        try {
            val task = Callable<Path> { NemotronModelManager.download(modelId, indicator) }
            return try {
                executor.submit(task).get(30, TimeUnit.SECONDS)
            } catch (t: ExecutionException) {
                throw t.cause ?: t
            }
        } finally {
            executor.shutdownNow()
        }
    }

    // ---- Nemotron-specific wiring ----

    fun test_the_catalog_lists_both_quants_as_non_bundled() {
        val ids = NemotronModelManager.AVAILABLE_MODELS.map { it.id }
        assertEquals(listOf("nemotron-q4_k_m", "nemotron-q8_0"), ids)
        for (model in NemotronModelManager.AVAILABLE_MODELS) {
            assertFalse("${model.id} must not be bundled (no Nemotron model ships in the plugin)", model.bundled)
            assertTrue("${model.id} needs a size label", model.sizeLabel.isNotBlank())
        }
        assertEquals("496 MB", NemotronModelManager.AVAILABLE_MODELS[0].sizeLabel)
        assertEquals("751 MB", NemotronModelManager.AVAILABLE_MODELS[1].sizeLabel)
    }

    fun test_expected_sha256_comes_from_the_bundled_manifest() {
        // The real nemotron/SHA256SUMS ships with the plugin; both quants are listed (fail-closed
        // otherwise). These are the LFS oids of the pinned commit, cross-checked against a download.
        assertEquals(
            "41c99fa5fb6f3d35f68e79adc3e755eca2232a8d921178bd647b71194792b8fd",
            NemotronModelManager.expectedSha256("nemotron-q4_k_m"),
        )
        assertEquals(
            "b94545b313b3223fda7b2857a52681da813935c2127643d1e9ff0c23d988089c",
            NemotronModelManager.expectedSha256("nemotron-q8_0"),
        )
    }

    fun test_a_model_id_missing_from_the_manifest_has_no_checksum() {
        assertNull("an unlisted id must have no checksum (fail-closed)", NemotronModelManager.expectedSha256("giant"))
    }

    fun test_download_url_pins_the_commit_and_maps_ids_to_hf_filenames() {
        val commit = "53ce288f69326b415aeef030cfcb02a08a8096dd"
        assertEquals(
            "https://huggingface.co/handy-computer/nemotron-3.5-asr-streaming-0.6b-gguf/resolve/$commit/nemotron-3.5-asr-streaming-0.6b-Q4_K_M.gguf",
            NemotronModelManager.downloadUrl("nemotron-q4_k_m"),
        )
        assertEquals(
            "https://huggingface.co/handy-computer/nemotron-3.5-asr-streaming-0.6b-gguf/resolve/$commit/nemotron-3.5-asr-streaming-0.6b-Q8_0.gguf",
            NemotronModelManager.downloadUrl("nemotron-q8_0"),
        )
        assertEquals(commit, NemotronModelManager.NEMOTRON_MODELS_REPO_COMMIT)
    }

    fun test_model_file_uses_the_gguf_naming() {
        // modelFile resolves against the real models dir, so assert the file name (the part that
        // matters): gguf-<id>.gguf, parallel to whisper's ggml-<id>.bin.
        assertEquals("gguf-nemotron-q4_k_m.gguf", NemotronModelManager.modelFile("nemotron-q4_k_m").fileName.toString())
        assertEquals("gguf-nemotron-q8_0.gguf", NemotronModelManager.modelFile("nemotron-q8_0").fileName.toString())
    }

    fun test_contains_routes_only_the_nemotron_ids() {
        assertTrue(NemotronModelManager.contains("nemotron-q4_k_m"))
        assertTrue(NemotronModelManager.contains("nemotron-q8_0"))
        assertFalse("whisper ids must not route to the Nemotron manager", NemotronModelManager.contains("base.en"))
        assertFalse(NemotronModelManager.contains("giant"))
    }

    // ---- download core (mirror of ModelManager, GGUF naming) ----

    fun test_a_fresh_download_streams_verifies_and_lands_as_a_gguf() {
        val payload = ByteArray(256 * 1024) { (it % 251).toByte() }
        val srv = startServer(payload)
        NemotronModelManager.sha256ForTest = { sha256Of(payload) }
        val indicator = FakeIndicator()

        val target = downloadInThread("nemotron-q4_k_m", indicator)

        assertEquals(dir!!.resolve("gguf-nemotron-q4_k_m.gguf"), target)
        assertArrayEquals("the installed model must be exactly what the server sent", payload, Files.readAllBytes(target))
        assertFalse("the .part file must be gone after a successful install", Files.exists(dir!!.resolve("gguf-nemotron-q4_k_m.gguf.part")))
        assertEquals("progress must reach 1.0", 1.0, indicator.getFraction())
        assertEquals(1, srv.requests.size)
        assertEquals("a fresh download must not send a Range header", null, srv.requests[0].rangeHeader)
    }

    fun test_an_interrupted_part_resumes_with_a_range_request() {
        val payload = ByteArray(128 * 1024) { (it * 7 % 256).toByte() }
        val srv = startServer(payload)
        NemotronModelManager.sha256ForTest = { sha256Of(payload) }
        Files.write(dir!!.resolve("gguf-nemotron-q8_0.gguf.part"), payload.copyOfRange(0, 10_000))

        val target = downloadInThread("nemotron-q8_0", FakeIndicator())

        assertArrayEquals(payload, Files.readAllBytes(target))
        assertEquals("the resume must fetch only the missing bytes", 1, srv.requests.size)
        assertEquals("bytes=10000-", srv.requests[0].rangeHeader)
    }

    fun test_a_download_without_a_listed_checksum_fails_closed_before_any_request() {
        val payload = ByteArray(8 * 1024) { (it % 7).toByte() }
        val srv = startServer(payload)
        // No sha256ForTest: the real (bundled) manifest is consulted, and "giant" is not in it.
        val error = runCatching { downloadInThread("giant", FakeIndicator()) }.exceptionOrNull()

        assertTrue("a missing checksum must fail closed, got: $error", error is IOException)
        assertTrue("the error must say why", error!!.message!!.contains("checksum", ignoreCase = true))
        assertEquals("fail-closed means the download never starts", 0, srv.requests.size)
        assertFalse(Files.exists(dir!!.resolve("gguf-giant.gguf")))
    }

    fun test_a_checksum_mismatch_is_removed_and_reported() {
        val payload = ByteArray(16 * 1024) { (it % 41).toByte() }
        startServer(payload)
        NemotronModelManager.sha256ForTest = { "0".repeat(64) }

        val error = runCatching { downloadInThread("nemotron-q4_k_m", FakeIndicator()) }.exceptionOrNull()

        assertTrue("a mismatch must be rejected, got: $error", error is IOException)
        assertTrue("the error must name the mismatch", error!!.message!!.contains("mismatch", ignoreCase = true))
        assertFalse("a failing download must not leave the target behind", Files.exists(dir!!.resolve("gguf-nemotron-q4_k_m.gguf")))
        assertFalse("a failing download must not leave the part behind", Files.exists(dir!!.resolve("gguf-nemotron-q4_k_m.gguf.part")))
    }

    fun test_stale_gguf_parts_are_cleaned_up_but_whisper_parts_are_left_alone() {
        val staleGguf = dir!!.resolve("gguf-nemotron-q8_0.gguf.part")
        val whisperPart = dir!!.resolve("ggml-tiny.en.bin.part")
        Files.write(staleGguf, byteArrayOf(1, 2, 3))
        Files.write(whisperPart, byteArrayOf(4, 5, 6))

        NemotronModelManager.cleanStaleParts(dir!!)

        assertFalse("an unlocked leftover Nemotron part must be removed", Files.exists(staleGguf))
        assertTrue("the Nemotron cleaner must not touch whisper's parts", Files.exists(whisperPart))
    }

    fun test_cleanup_skips_a_part_whose_lock_is_held() {
        val stale = dir!!.resolve("gguf-nemotron-q4_k_m.gguf.part")
        Files.write(stale, byteArrayOf(1, 2, 3))
        val lockFile = dir!!.resolve("gguf-nemotron-q4_k_m.gguf.download.lock")

        FileLock(lockFile, 30).use {
            NemotronModelManager.cleanStaleParts(dir!!)
            assertTrue("a part whose lock is held belongs to a live download and must stay", Files.exists(stale))
        }
        NemotronModelManager.cleanStaleParts(dir!!)
        assertFalse("once the lock is free the part is stale and removable", Files.exists(stale))
    }
}