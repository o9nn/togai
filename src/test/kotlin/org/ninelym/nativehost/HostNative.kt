package org.ninelym.nativehost

import org.junit.Assume.assumeTrue
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Locates the host (linux-x86_64) build of the app's JNI libraries made by
 * `gradle :app:buildHostNative` (app/src/main/cpp/build-host.sh) and the small GGUF test model.
 * Tests using them are skipped (assumeTrue) when the libraries were not built.
 */
object HostNative {
    /** Directory of the host libraries: system property `togai.hostNativeDir` or app/build/host-native/bin. */
    val libDir: File = File(System.getProperty("togai.hostNativeDir") ?: "build/host-native/bin").absoluteFile

    /** The host build of [name] (e.g. "llama-jni"), skipping the calling test when it is absent. */
    fun requireLibrary(name: String): File {
        val lib = File(libDir, "lib$name.so")
        assumeTrue(
            "Host JNI library $lib not built; run: gradle :app:buildHostNative",
            System.getProperty("os.name").lowercase().contains("linux") && lib.isFile
        )
        return lib
    }

    /** tinyllamas stories260K (1.2 MB, llama architecture, 512-token vocabulary, no chat template). */
    private const val MODEL_URL = "https://huggingface.co/ggml-org/models/resolve/main/tinyllamas/stories260K.gguf"

    /**
     * The test model, downloaded once into app/build/test-models; skips the calling test when it
     * cannot be downloaded.
     */
    fun requireTestModel(): File {
        val file = File("build/test-models/stories260K.gguf").absoluteFile
        if (file.isFile && file.length() > 0) return file
        file.parentFile.mkdirs()
        val downloaded = runCatching {
            val connection = URL(MODEL_URL).openConnection() as HttpURLConnection
            connection.instanceFollowRedirects = true
            connection.connectTimeout = 30_000
            connection.readTimeout = 60_000
            check(connection.responseCode == 200) { "HTTP ${connection.responseCode}" }
            val tmp = File(file.parentFile, file.name + ".part")
            connection.inputStream.use { input -> tmp.outputStream().use { input.copyTo(it) } }
            check(tmp.renameTo(file)) { "could not move $tmp" }
        }
        assumeTrue("Could not download $MODEL_URL: ${downloaded.exceptionOrNull()?.message}", downloaded.isSuccess && file.isFile)
        return file
    }
}
