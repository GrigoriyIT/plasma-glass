#include <jni.h>
#include <android/log.h>
#include <string>
#include <vector>
#include "llama.h"

#define TAG "LlamaJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

extern "C" {

JNIEXPORT jlong JNICALL
Java_local_recorder_llm_LlamaNative_loadModel(JNIEnv *env, jobject, jstring jpath) {
    static bool backend_ready = false;
    if (!backend_ready) {
        llama_log_set([](enum ggml_log_level level, const char *text, void *) {
            if (level >= GGML_LOG_LEVEL_ERROR) __android_log_print(ANDROID_LOG_WARN, TAG, "%s", text);
        }, nullptr);
        llama_backend_init();
        backend_ready = true;
    }
    const char *path = env->GetStringUTFChars(jpath, nullptr);
    llama_model_params mp = llama_model_default_params();
    mp.n_gpu_layers = 0;   // CPU only
    llama_model *model = llama_model_load_from_file(path, mp);
    env->ReleaseStringUTFChars(jpath, path);
    if (!model) { LOGE("failed to load model"); return 0; }
    return (jlong) model;
}

JNIEXPORT void JNICALL
Java_local_recorder_llm_LlamaNative_freeModel(JNIEnv *, jobject, jlong model_ptr) {
    if (model_ptr) llama_model_free((llama_model *) model_ptr);
}

JNIEXPORT jstring JNICALL
Java_local_recorder_llm_LlamaNative_generate(
        JNIEnv *env, jobject, jlong model_ptr, jstring jsystem, jstring juser,
        jint n_ctx, jint max_tokens, jint n_threads) {
    auto *model = (llama_model *) model_ptr;
    const llama_vocab *vocab = llama_model_get_vocab(model);

    const char *sys_c = env->GetStringUTFChars(jsystem, nullptr);
    const char *usr_c = env->GetStringUTFChars(juser, nullptr);
    std::string sys = sys_c, usr = usr_c;
    env->ReleaseStringUTFChars(jsystem, sys_c);
    env->ReleaseStringUTFChars(juser, usr_c);

    // Format as ChatML (what Qwen2.5 expects).
    llama_chat_message msgs[2] = {{"system", sys.c_str()}, {"user", usr.c_str()}};
    int cap = (int) (2 * (sys.size() + usr.size()) + 512);
    std::vector<char> fmt(cap);
    int need = llama_chat_apply_template("chatml", msgs, 2, true, fmt.data(), cap);
    if (need > cap) { fmt.resize(need + 1); need = llama_chat_apply_template("chatml", msgs, 2, true, fmt.data(), need + 1); }
    if (need <= 0) { LOGE("chat template failed"); return env->NewStringUTF(""); }
    std::string prompt(fmt.data(), need);

    // Context
    llama_context_params cp = llama_context_default_params();
    cp.n_ctx = (uint32_t) n_ctx;
    // The whole prompt is submitted as one logical batch (llama_batch_get_one), so n_batch must
    // cover it or llama_decode hits GGML_ASSERT(n_tokens <= n_batch) and aborts the process.
    // Prompts are already capped at n_ctx-16 below, so sizing the batch to n_ctx is enough;
    // the physical micro-batch stays small to keep the compute buffer modest.
    cp.n_batch = (uint32_t) n_ctx;
    cp.n_ubatch = 512;
    cp.n_threads = n_threads;
    cp.n_threads_batch = n_threads;
    llama_context *ctx = llama_init_from_model(model, cp);
    if (!ctx) { LOGE("failed to create context"); return env->NewStringUTF(""); }

    // Tokenize prompt
    int n_prompt = -llama_tokenize(vocab, prompt.c_str(), (int) prompt.size(), nullptr, 0, true, true);
    std::vector<llama_token> toks(n_prompt);
    if (llama_tokenize(vocab, prompt.c_str(), (int) prompt.size(), toks.data(), n_prompt, true, true) < 0) {
        llama_free(ctx); LOGE("tokenize failed"); return env->NewStringUTF("");
    }
    if (n_prompt > n_ctx - 16) { llama_free(ctx); LOGE("prompt too long: %d", n_prompt); return env->NewStringUTF(""); }

    // Sampler: low temperature for factual summaries.
    llama_sampler *smpl = llama_sampler_chain_init(llama_sampler_chain_default_params());
    llama_sampler_chain_add(smpl, llama_sampler_init_min_p(0.05f, 1));
    llama_sampler_chain_add(smpl, llama_sampler_init_temp(0.3f));
    llama_sampler_chain_add(smpl, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));

    LOGI("generate: prompt %d tokens, ctx %d", n_prompt, n_ctx);
    std::string out;
    llama_batch batch = llama_batch_get_one(toks.data(), n_prompt);
    llama_token cur = 0;
    int n_decoded = 0;
    while (true) {
        if (llama_decode(ctx, batch) != 0) { LOGE("decode failed"); break; }
        llama_token id = llama_sampler_sample(smpl, ctx, -1);
        if (llama_vocab_is_eog(vocab, id)) break;
        char buf[256];
        int n = llama_token_to_piece(vocab, id, buf, sizeof(buf), 0, true);
        if (n > 0) out.append(buf, n);
        if (++n_decoded >= max_tokens) break;
        cur = id;
        batch = llama_batch_get_one(&cur, 1);
    }

    llama_sampler_free(smpl);
    llama_free(ctx);
    LOGI("generate done: %d tokens", n_decoded);
    return env->NewStringUTF(out.c_str());
}

} // extern "C"
