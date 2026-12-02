package com.dex.adfree.ai

import android.content.Context

/** Receives the model's reply piece by piece; return false to stop. Kept by name (called from native code). */
interface PieceCallback {
    fun onPiece(piece: String): Boolean
}

/** On-device language model (llama.cpp). One model at a time; call from a single background thread. */
object Llm {
    private var initialised = false

    /** Null when ready, else a message for the user. */
    fun prepare(context: Context): String? {
        if (initialised) return null
        return try {
            System.loadLibrary("hhllm")
            nativeInit(context.applicationInfo.nativeLibraryDir)
            initialised = true
            null
        } catch (e: UnsatisfiedLinkError) {
            "This phone can't run the AI model (it needs a 64-bit ARM phone)."
        }
    }

    /** Null when loaded, else a message. */
    fun load(path: String, contextSize: Int): String? = nativeLoad(path, contextSize).ifEmpty { null }

    /** Null when finished, else a message. */
    fun generate(system: String, user: String, maxNew: Int, temp: Float, cb: PieceCallback): String? =
        nativeGenerate(system, user, maxNew, temp, cb).ifEmpty { null }

    fun cancel() = nativeCancel()
    fun unload() = nativeUnload()

    private external fun nativeInit(backendDir: String)
    private external fun nativeLoad(path: String, nCtx: Int): String
    private external fun nativeGenerate(system: String, user: String, maxNew: Int, temp: Float, cb: PieceCallback): String
    private external fun nativeCancel()
    private external fun nativeUnload()
}
