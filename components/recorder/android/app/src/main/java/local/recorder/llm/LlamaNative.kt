package local.recorder.llm

/** JNI bridge to llama.cpp (libllm.so), built standalone with a self-contained static ggml. */
object LlamaNative {
    init { System.loadLibrary("llm") }

    external fun loadModel(path: String): Long
    external fun freeModel(ptr: Long)

    /** One-shot chat completion (ChatML). Returns the assistant text. */
    external fun generate(
        modelPtr: Long, system: String, user: String,
        nCtx: Int, maxTokens: Int, nThreads: Int,
    ): String
}
