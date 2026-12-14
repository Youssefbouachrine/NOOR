package com.noor.app

import android.content.Context
import java.io.Closeable
import java.io.File

/**
 * On-device SmolVLM-500M wrapper backed by `llama.cpp` (`libnoor_vlm.so`).
 */
class SmolVlmEngine(context: Context) : Closeable {

    val modelsDir: File = File(context.getExternalFilesDir(null), "models").apply {
        mkdirs()
    }

    private var nativeHandle: Long = 0L

    val isModelLoaded: Boolean
        get() = nativeHandle != 0L

    fun findModelFiles(): Pair<File?, File?> {
        val files = modelsDir.listFiles()?.filter { it.isFile && it.name.endsWith(".gguf", ignoreCase = true) }
            ?: emptyList()
        val mmproj = files.firstOrNull { it.name.contains("mmproj", ignoreCase = true) }
        val model = files.firstOrNull { !it.name.contains("mmproj", ignoreCase = true) }
        return model to mmproj
    }

    @Synchronized
    fun loadDefaultModels(): Result<String> {
        if (!isLibraryLoaded) {
            return Result.failure(
                IllegalStateException(loadError ?: "libnoor_vlm.so not built yet")
            )
        }
        if (nativeHandle != 0L) {
            return Result.success("Model already loaded")
        }

        val (modelFile, mmprojFile) = findModelFiles()
        if (modelFile == null || mmprojFile == null) {
            return Result.failure(
                IllegalStateException(
                    "Place SmolVLM-500M .gguf and mmproj .gguf in ${modelsDir.absolutePath}"
                )
            )
        }

        val threads = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 6)
        val handle = nativeInit(modelFile.absolutePath, mmprojFile.absolutePath, threads)
        if (handle == 0L) {
            return Result.failure(IllegalStateException("Failed to initialize SmolVLM-500M"))
        }
        nativeHandle = handle
        return Result.success("Loaded ${modelFile.name} ($threads threads)")
    }

    @Volatile
    var progressListener: ((String) -> Unit)? = null

    @Suppress("unused") // Called from noor_vlm_jni.cpp
    fun onNativeProgress(stage: String) {
        progressListener?.invoke(stage)
    }

    @Synchronized
    fun describeJpeg(jpegBytes: ByteArray, language: Speaker.Language): String {
        if (nativeHandle == 0L) return ""
        val prompt = when (language) {
            Speaker.Language.FRENCH ->
                "En une phrase très courte en français pour une personne aveugle, indique les obstacles, escaliers, personnes ou panneaux devant."
            Speaker.Language.ARABIC ->
                "In one very short sentence for a blind person, name any obstacle, stairs, person, or sign ahead."
            Speaker.Language.ENGLISH ->
                "In one very short sentence for a blind person, name any obstacle, stairs, person, or sign ahead."
        }
        val raw = nativeDescribeJpeg(nativeHandle, jpegBytes, prompt, MAX_TOKENS)
        return raw
            .replace("<end_of_utterance>", "")
            .replace("<|im_end|>", "")
            .trim()
    }

    @Synchronized
    override fun close() {
        if (isLibraryLoaded && nativeHandle != 0L) {
            nativeRelease(nativeHandle)
            nativeHandle = 0L
        }
    }

    private external fun nativeInit(modelPath: String, mmprojPath: String, nThreads: Int): Long
    private external fun nativeDescribeJpeg(
        handle: Long,
        jpegBytes: ByteArray,
        prompt: String,
        maxTokens: Int
    ): String
    private external fun nativeRelease(handle: Long)

    companion object {
        private const val MAX_TOKENS = 24

        val isLibraryLoaded: Boolean
        val loadError: String?

        init {
            var loaded = false
            var err: String? = null
            try {
                System.loadLibrary("noor_vlm")
                loaded = true
            } catch (e: UnsatisfiedLinkError) {
                err = e.message ?: "libnoor_vlm.so not found"
            }
            isLibraryLoaded = loaded
            loadError = err
        }
    }
}
