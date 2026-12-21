/**
 * JNI bridge between org.ninelym.jni.LlamaCppJni and llama.cpp.
 *
 * A loaded model is a native session (model + context + sampler state) addressed by an opaque
 * handle. Generation streams every decoded piece of text to a Kotlin callback, stops on an
 * end-of-generation token, the token limit, a full context, the callback returning false, or
 * nativeCancel. The KV cache keeps the tokens of the previous request so a follow-up prompt that
 * shares its prefix (a growing chat) only evaluates the new tokens.
 */

#include <jni.h>

#include <algorithm>
#include <atomic>
#include <cstdint>
#include <cstring>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

#include "llama.h"
#include "native_common.h"

#define TAG "llama-jni"

namespace {

/** Why a generation ended; mirrors LlamaCppJni.FinishReason on the Kotlin side. */
enum finish_reason : jint {
    FINISH_EOG = 0,
    FINISH_MAX_TOKENS = 1,
    FINISH_CANCELLED = 2,
    FINISH_CONTEXT_FULL = 3,
    FINISH_CALLBACK_STOP = 4,
};

struct llama_session {
    llama_model * model = nullptr;
    llama_context * ctx = nullptr;
    const llama_vocab * vocab = nullptr;
    int32_t n_ctx = 0;
    int32_t n_batch = 0;
    std::vector<llama_token> cached;  // tokens whose state is in the context memory (seq 0)
    std::atomic<bool> cancel{false};
    std::mutex mutex;                  // one generation / tokenization at a time per session

    ~llama_session() {
        if (ctx != nullptr) llama_free(ctx);
        if (model != nullptr) llama_model_free(model);
    }
};

std::once_flag g_backend_once;
bool g_backend_ok = false;

void log_callback(enum ggml_log_level level, const char * text, void * /*user_data*/) {
    if (level == GGML_LOG_LEVEL_ERROR) {
        TOGAI_LOG(TOGAI_ERROR, TAG, "%s", text);
    } else if (level == GGML_LOG_LEVEL_WARN) {
        TOGAI_LOG(TOGAI_WARN, TAG, "%s", text);
    }
}

bool init_backend() {
    std::call_once(g_backend_once, [] {
        llama_log_set(log_callback, nullptr);
        g_backend_ok = togai::ensure_cpu_backend();
        llama_backend_init();
    });
    return g_backend_ok;
}

llama_session * session_from(JNIEnv * env, jlong handle) {
    if (handle == 0) {
        togai::throw_java(env, "java/lang/IllegalStateException", "No model loaded (handle is 0)");
        return nullptr;
    }
    return reinterpret_cast<llama_session *>(handle);
}

/** Length of the longest prefix of [s] that does not end inside a UTF-8 sequence. */
size_t complete_utf8_prefix(const std::string & s) {
    const size_t n = s.size();
    // look at most 3 bytes back for the start of the last sequence
    for (size_t back = 1; back <= 4 && back <= n; ++back) {
        const auto c = static_cast<unsigned char>(s[n - back]);
        if ((c & 0xC0) == 0x80) continue;  // continuation byte
        size_t need = 1;
        if ((c & 0xE0) == 0xC0) need = 2;
        else if ((c & 0xF0) == 0xE0) need = 3;
        else if ((c & 0xF8) == 0xF0) need = 4;
        return back >= need ? n : n - back;
    }
    return n;  // only continuation bytes (invalid): pass through
}

std::string token_to_piece(const llama_vocab * vocab, llama_token token, bool special) {
    char buf[256];
    int32_t n = llama_token_to_piece(vocab, token, buf, sizeof(buf), 0, special);
    if (n >= 0) {
        return std::string(buf, static_cast<size_t>(n));
    }
    std::string big(static_cast<size_t>(-n), '\0');
    n = llama_token_to_piece(vocab, token, &big[0], static_cast<int32_t>(big.size()), 0, special);
    return n >= 0 ? big.substr(0, static_cast<size_t>(n)) : std::string();
}

std::vector<llama_token> tokenize(const llama_vocab * vocab, const std::string & text, bool add_special, bool parse_special) {
    int32_t n = -llama_tokenize(vocab, text.data(), static_cast<int32_t>(text.size()), nullptr, 0, add_special, parse_special);
    if (n <= 0) {
        // 0 tokens, or an error reported as INT32_MIN
        return std::vector<llama_token>();
    }
    std::vector<llama_token> tokens(static_cast<size_t>(n));
    n = llama_tokenize(vocab, text.data(), static_cast<int32_t>(text.size()), tokens.data(), n, add_special, parse_special);
    if (n < 0) {
        return std::vector<llama_token>();
    }
    tokens.resize(static_cast<size_t>(n));
    return tokens;
}

/** Evaluates [tokens] starting at position [pos0]; logits are requested for the last one. */
int32_t evaluate(llama_session * s, llama_batch_ext * batch, const llama_token * tokens, int32_t n_tokens, llama_pos pos0) {
    for (int32_t start = 0; start < n_tokens; start += s->n_batch) {
        const int32_t n = std::min(s->n_batch, n_tokens - start);
        llama_batch_ext_clear(batch);
        for (int32_t i = 0; i < n; ++i) {
            const int32_t idx = llama_batch_ext_add_token(batch, 0, tokens[start + i]);
            if (idx < 0) return -100 + idx;
            const llama_pos pos = pos0 + start + i;
            llama_batch_ext_set_pos(batch, idx, &pos);
        }
        if (start + n == n_tokens) {
            llama_batch_ext_set_output_logits(batch, n - 1, true);
        }
        const int32_t rc = llama_process(s->ctx, LLAMA_PROCESS_TYPE_DECODE, batch);
        if (rc != 0) return rc;
    }
    return 0;
}

llama_sampler * make_sampler(const llama_vocab * vocab, jfloat temperature, jfloat top_p, jint top_k, jfloat min_p,
                             jfloat repeat_penalty, jint repeat_last_n, jlong seed) {
    llama_sampler_chain_params params = llama_sampler_chain_default_params();
    params.no_perf = true;
    llama_sampler * chain = llama_sampler_chain_init(params);
    if (repeat_penalty > 0.0f && repeat_penalty != 1.0f && repeat_last_n != 0) {
        llama_sampler_chain_add(chain, llama_sampler_init_penalties(llama_vocab_n_tokens(vocab), repeat_last_n, repeat_penalty, 0.0f, 0.0f));
    }
    if (temperature <= 0.0f) {
        llama_sampler_chain_add(chain, llama_sampler_init_greedy());
        return chain;
    }
    if (top_k > 0) llama_sampler_chain_add(chain, llama_sampler_init_top_k(top_k));
    if (top_p > 0.0f && top_p < 1.0f) llama_sampler_chain_add(chain, llama_sampler_init_top_p(top_p, 1));
    if (min_p > 0.0f) llama_sampler_chain_add(chain, llama_sampler_init_min_p(min_p, 1));
    llama_sampler_chain_add(chain, llama_sampler_init_temp(temperature));
    const uint32_t s = seed < 0 ? LLAMA_DEFAULT_SEED : static_cast<uint32_t>(seed);
    llama_sampler_chain_add(chain, llama_sampler_init_dist(s));
    return chain;
}

jobjectArray to_string_array(JNIEnv * env, const std::vector<std::string> & values) {
    jclass string_class = env->FindClass("java/lang/String");
    jobjectArray array = env->NewObjectArray(static_cast<jsize>(values.size()), string_class, nullptr);
    env->DeleteLocalRef(string_class);
    if (array == nullptr) return nullptr;
    for (size_t i = 0; i < values.size(); ++i) {
        jstring s = togai::from_utf8(env, values[i]);
        env->SetObjectArrayElement(array, static_cast<jsize>(i), s);
        env->DeleteLocalRef(s);
    }
    return array;
}

std::vector<std::string> from_string_array(JNIEnv * env, jobjectArray array) {
    std::vector<std::string> out;
    if (array == nullptr) return out;
    const jsize n = env->GetArrayLength(array);
    out.reserve(static_cast<size_t>(n));
    for (jsize i = 0; i < n; ++i) {
        auto s = static_cast<jstring>(env->GetObjectArrayElement(array, i));
        out.push_back(togai::to_utf8(env, s));
        env->DeleteLocalRef(s);
    }
    return out;
}

} // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_org_ninelym_jni_LlamaCppJni_nativeInit(JNIEnv *, jclass) {
    return init_backend() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jstring JNICALL
Java_org_ninelym_jni_LlamaCppJni_nativeVersion(JNIEnv * env, jclass) {
    return togai::from_utf8(env, std::string("llama.cpp ") + LLAMA_CPP_BUILD_TAG + " (" + LLAMA_CPP_COMMIT + ")");
}

JNIEXPORT jstring JNICALL
Java_org_ninelym_jni_LlamaCppJni_nativeSystemInfo(JNIEnv * env, jclass) {
    init_backend();
    return togai::from_utf8(env, llama_print_system_info());
}

JNIEXPORT jlong JNICALL
Java_org_ninelym_jni_LlamaCppJni_nativeLoadModel(JNIEnv * env, jclass, jstring jpath, jint n_ctx, jint n_threads) {
    if (!init_backend()) {
        togai::throw_java(env, "java/lang/IllegalStateException",
                          "No ggml CPU backend could be loaded (libggml-cpu-*.so missing next to libllama-jni.so)");
        return 0;
    }
    const std::string path = togai::to_utf8(env, jpath);
    llama_model_params mparams = llama_model_default_params();
    mparams.n_gpu_layers = 0;
    llama_model * model = llama_model_load_from_file(path.c_str(), mparams);
    if (model == nullptr) {
        togai::throw_java(env, "java/lang/IllegalArgumentException",
                          "llama.cpp could not load the GGUF model at " + path + " (missing, unreadable, or unsupported format/architecture)");
        return 0;
    }

    auto session = std::make_unique<llama_session>();
    session->model = model;
    session->vocab = llama_model_get_vocab(model);

    const int32_t n_ctx_train = llama_model_n_ctx_train(model);
    int32_t ctx_size = n_ctx > 0 ? n_ctx : std::min<int32_t>(n_ctx_train > 0 ? n_ctx_train : 4096, 4096);
    if (n_ctx_train > 0) ctx_size = std::min(ctx_size, n_ctx_train);

    llama_context_params cparams = llama_context_default_params();
    cparams.n_ctx = static_cast<uint32_t>(ctx_size);
    cparams.n_batch = static_cast<uint32_t>(std::min(ctx_size, 512));
    cparams.n_ubatch = cparams.n_batch;
    cparams.n_seq_max = 1;
    cparams.n_threads = n_threads > 0 ? n_threads : 4;
    cparams.n_threads_batch = cparams.n_threads;
    cparams.no_perf = true;
    session->ctx = llama_init_from_model(model, cparams);
    if (session->ctx == nullptr) {
        togai::throw_java(env, "java/lang/IllegalStateException",
                          "llama.cpp could not create a context of " + std::to_string(ctx_size) + " tokens for " + path + " (out of memory?)");
        return 0;  // session destructor frees the model
    }
    session->n_ctx = static_cast<int32_t>(llama_n_ctx(session->ctx));
    session->n_batch = static_cast<int32_t>(llama_n_batch(session->ctx));
    llama_set_abort_callback(session->ctx, [](void * data) -> bool {
        return static_cast<llama_session *>(data)->cancel.load();
    }, session.get());
    return reinterpret_cast<jlong>(session.release());
}

JNIEXPORT void JNICALL
Java_org_ninelym_jni_LlamaCppJni_nativeFreeModel(JNIEnv *, jclass, jlong handle) {
    if (handle == 0) return;
    auto * s = reinterpret_cast<llama_session *>(handle);
    s->cancel.store(true);
    { std::lock_guard<std::mutex> lock(s->mutex); }  // wait for a running generation to stop
    delete s;
}

JNIEXPORT void JNICALL
Java_org_ninelym_jni_LlamaCppJni_nativeCancel(JNIEnv *, jclass, jlong handle) {
    if (handle == 0) return;
    reinterpret_cast<llama_session *>(handle)->cancel.store(true);
}

JNIEXPORT void JNICALL
Java_org_ninelym_jni_LlamaCppJni_nativeClearCache(JNIEnv * env, jclass, jlong handle) {
    llama_session * s = session_from(env, handle);
    if (s == nullptr) return;
    std::lock_guard<std::mutex> lock(s->mutex);
    llama_memory_clear(llama_get_memory(s->ctx), true);
    s->cached.clear();
}

JNIEXPORT jstring JNICALL
Java_org_ninelym_jni_LlamaCppJni_nativeApplyChatTemplate(JNIEnv * env, jclass, jlong handle, jobjectArray jroles,
                                                       jobjectArray jcontents, jboolean add_assistant, jstring jtemplate) {
    llama_session * s = session_from(env, handle);
    if (s == nullptr) return nullptr;
    const std::vector<std::string> roles = from_string_array(env, jroles);
    const std::vector<std::string> contents = from_string_array(env, jcontents);
    if (roles.size() != contents.size()) {
        togai::throw_java(env, "java/lang/IllegalArgumentException", "roles and contents differ in length");
        return nullptr;
    }
    std::string tmpl;
    if (jtemplate != nullptr) {
        tmpl = togai::to_utf8(env, jtemplate);
    } else {
        const char * builtin = llama_model_chat_template(s->model, nullptr);
        if (builtin == nullptr) {
            togai::throw_java(env, "java/lang/IllegalStateException",
                              "The model has no chat template in its GGUF metadata; pass a template name such as \"chatml\"");
            return nullptr;
        }
        tmpl = builtin;
    }
    std::vector<llama_chat_message> chat(roles.size());
    for (size_t i = 0; i < roles.size(); ++i) {
        chat[i].role = roles[i].c_str();
        chat[i].content = contents[i].c_str();
    }
    size_t total = 0;
    for (const auto & c : contents) total += c.size();
    std::vector<char> buf(std::max<size_t>(2 * total + 1024, 4096));
    int32_t n = llama_chat_apply_template(tmpl.c_str(), chat.data(), chat.size(), add_assistant == JNI_TRUE,
                                          buf.data(), static_cast<int32_t>(buf.size()));
    if (n > static_cast<int32_t>(buf.size())) {
        buf.resize(static_cast<size_t>(n) + 1);
        n = llama_chat_apply_template(tmpl.c_str(), chat.data(), chat.size(), add_assistant == JNI_TRUE,
                                      buf.data(), static_cast<int32_t>(buf.size()));
    }
    if (n < 0) {
        togai::throw_java(env, "java/lang/IllegalStateException",
                          "llama.cpp does not support this chat template (llama_chat_apply_template only knows its built-in "
                          "template list): " + tmpl.substr(0, 200));
        return nullptr;
    }
    return togai::from_utf8(env, std::string(buf.data(), static_cast<size_t>(n)));
}

JNIEXPORT jintArray JNICALL
Java_org_ninelym_jni_LlamaCppJni_nativeTokenize(JNIEnv * env, jclass, jlong handle, jstring jtext, jboolean add_special,
                                              jboolean parse_special) {
    llama_session * s = session_from(env, handle);
    if (s == nullptr) return nullptr;
    const std::string text = togai::to_utf8(env, jtext);
    const std::vector<llama_token> tokens = tokenize(s->vocab, text, add_special == JNI_TRUE, parse_special == JNI_TRUE);
    jintArray out = env->NewIntArray(static_cast<jsize>(tokens.size()));
    if (out != nullptr && !tokens.empty()) {
        env->SetIntArrayRegion(out, 0, static_cast<jsize>(tokens.size()), tokens.data());
    }
    return out;
}

JNIEXPORT jstring JNICALL
Java_org_ninelym_jni_LlamaCppJni_nativeDetokenize(JNIEnv * env, jclass, jlong handle, jintArray jtokens) {
    llama_session * s = session_from(env, handle);
    if (s == nullptr) return nullptr;
    const jsize n = env->GetArrayLength(jtokens);
    std::vector<llama_token> tokens(static_cast<size_t>(n));
    if (n > 0) env->GetIntArrayRegion(jtokens, 0, n, tokens.data());
    std::string text;
    for (llama_token t : tokens) text += token_to_piece(s->vocab, t, false);
    return togai::from_utf8(env, text);
}

/**
 * Generates a continuation of [jprompt] (already formatted, e.g. by nativeApplyChatTemplate).
 * Returns [promptTokens, reusedTokens, generatedTokens, finishReason].
 */
JNIEXPORT jintArray JNICALL
Java_org_ninelym_jni_LlamaCppJni_nativeGenerate(JNIEnv * env, jclass, jlong handle, jstring jprompt, jfloat temperature,
                                              jfloat top_p, jint top_k, jfloat min_p, jfloat repeat_penalty,
                                              jint repeat_last_n, jlong seed, jint max_tokens, jobject callback) {
    llama_session * s = session_from(env, handle);
    if (s == nullptr) return nullptr;
    if (callback == nullptr) {
        togai::throw_java(env, "java/lang/IllegalArgumentException", "callback is null");
        return nullptr;
    }
    jclass cb_class = env->GetObjectClass(callback);
    jmethodID on_token = env->GetMethodID(cb_class, "onToken", "(Ljava/lang/String;)Z");
    env->DeleteLocalRef(cb_class);
    if (on_token == nullptr) return nullptr;  // NoSuchMethodError pending

    std::lock_guard<std::mutex> lock(s->mutex);
    s->cancel.store(false);

    const std::string prompt = togai::to_utf8(env, jprompt);
    // Tokens already in memory carry the BOS; add it only when the prompt starts a fresh context
    std::vector<llama_token> tokens = tokenize(s->vocab, prompt, true, true);
    if (tokens.empty()) {
        togai::throw_java(env, "java/lang/IllegalArgumentException", "The prompt produced no tokens");
        return nullptr;
    }
    const int32_t n_prompt = static_cast<int32_t>(tokens.size());
    if (n_prompt >= s->n_ctx) {
        togai::throw_java(env, "java/lang/IllegalArgumentException",
                          "The prompt is " + std::to_string(n_prompt) + " tokens but the context holds " +
                          std::to_string(s->n_ctx) + "; shorten the conversation or load the model with a larger context");
        return nullptr;
    }

    // Reuse the cached prefix; at least the last prompt token is evaluated to get fresh logits
    llama_memory_t mem = llama_get_memory(s->ctx);
    size_t n_common = 0;
    while (n_common < s->cached.size() && n_common < tokens.size() && s->cached[n_common] == tokens[n_common]) ++n_common;
    if (n_common == tokens.size()) --n_common;
    if (n_common < s->cached.size()) {
        if (!llama_memory_seq_rm(mem, 0, static_cast<llama_pos>(n_common), -1)) {
            llama_memory_clear(mem, true);
            n_common = 0;
        }
    }
    s->cached.assign(tokens.begin(), tokens.begin() + static_cast<long>(n_common));

    llama_batch_ext * batch = llama_batch_ext_init(s->ctx);
    std::unique_ptr<llama_batch_ext, void (*)(llama_batch_ext *)> batch_guard(batch, llama_batch_ext_free);
    llama_sampler * sampler = make_sampler(s->vocab, temperature, top_p, top_k, min_p, repeat_penalty, repeat_last_n, seed);
    std::unique_ptr<llama_sampler, void (*)(llama_sampler *)> sampler_guard(sampler, llama_sampler_free);

    auto fail = [&](int32_t rc, const char * stage) -> jintArray {
        llama_memory_clear(mem, true);
        s->cached.clear();
        togai::throw_java(env, "java/lang/IllegalStateException",
                          std::string("llama.cpp failed while ") + stage + " (code " + std::to_string(rc) + ")");
        return nullptr;
    };
    auto result = [&](int32_t generated, jint reason) -> jintArray {
        jint values[4] = {n_prompt, static_cast<jint>(n_common), generated, reason};
        jintArray out = env->NewIntArray(4);
        if (out != nullptr) env->SetIntArrayRegion(out, 0, 4, values);
        return out;
    };

    int32_t rc = evaluate(s, batch, tokens.data() + n_common, n_prompt - static_cast<int32_t>(n_common),
                          static_cast<llama_pos>(n_common));
    if (rc == 2 || s->cancel.load()) {
        llama_memory_clear(mem, true);
        s->cached.clear();
        return result(0, FINISH_CANCELLED);
    }
    if (rc != 0) return fail(rc, "evaluating the prompt");
    s->cached = tokens;

    std::string pending;  // bytes of an incomplete UTF-8 sequence
    int32_t generated = 0;
    jint reason = FINISH_MAX_TOKENS;
    const int32_t limit = max_tokens > 0 ? max_tokens : s->n_ctx;
    while (generated < limit) {
        if (s->cancel.load()) { reason = FINISH_CANCELLED; break; }
        const llama_token token = llama_sampler_sample(sampler, s->ctx, -1);
        if (llama_vocab_is_eog(s->vocab, token)) { reason = FINISH_EOG; break; }
        ++generated;

        pending += token_to_piece(s->vocab, token, false);
        const size_t ready = complete_utf8_prefix(pending);
        if (ready > 0) {
            jstring piece = togai::from_utf8(env, pending.substr(0, ready));
            pending.erase(0, ready);
            const jboolean go_on = env->CallBooleanMethod(callback, on_token, piece);
            env->DeleteLocalRef(piece);
            if (env->ExceptionCheck()) return nullptr;  // rethrown to Kotlin
            if (go_on == JNI_FALSE) { reason = FINISH_CALLBACK_STOP; break; }
        }

        if (static_cast<int32_t>(s->cached.size()) + 1 >= s->n_ctx) { reason = FINISH_CONTEXT_FULL; break; }
        if (generated >= limit) break;
        rc = evaluate(s, batch, &token, 1, static_cast<llama_pos>(s->cached.size()));
        if (rc == 2 || s->cancel.load()) {
            // the token may or may not be in memory: drop it to keep cached and memory in sync
            if (!llama_memory_seq_rm(mem, 0, static_cast<llama_pos>(s->cached.size()), -1)) {
                llama_memory_clear(mem, true);
                s->cached.clear();
            }
            reason = FINISH_CANCELLED;
            break;
        }
        if (rc != 0) return fail(rc, "generating");
        s->cached.push_back(token);
    }
    if (!pending.empty() && reason != FINISH_CANCELLED) {
        jstring piece = togai::from_utf8(env, pending);
        env->CallBooleanMethod(callback, on_token, piece);
        env->DeleteLocalRef(piece);
        if (env->ExceptionCheck()) return nullptr;
    }
    return result(generated, reason);
}

/** Model metadata as alternating key/value strings. */
JNIEXPORT jobjectArray JNICALL
Java_org_ninelym_jni_LlamaCppJni_nativeModelInfo(JNIEnv * env, jclass, jlong handle) {
    llama_session * s = session_from(env, handle);
    if (s == nullptr) return nullptr;
    std::vector<std::string> kv;
    char buf[512];
    llama_model_desc(s->model, buf, sizeof(buf));
    kv.emplace_back("description"); kv.emplace_back(buf);
    kv.emplace_back("size_bytes"); kv.emplace_back(std::to_string(llama_model_size(s->model)));
    kv.emplace_back("n_params"); kv.emplace_back(std::to_string(llama_model_n_params(s->model)));
    kv.emplace_back("n_ctx_train"); kv.emplace_back(std::to_string(llama_model_n_ctx_train(s->model)));
    kv.emplace_back("n_ctx"); kv.emplace_back(std::to_string(s->n_ctx));
    kv.emplace_back("n_vocab"); kv.emplace_back(std::to_string(llama_vocab_n_tokens(s->vocab)));
    const char * tmpl = llama_model_chat_template(s->model, nullptr);
    kv.emplace_back("chat_template"); kv.emplace_back(tmpl != nullptr ? tmpl : "");
    const int32_t n_meta = llama_model_meta_count(s->model);
    for (int32_t i = 0; i < n_meta; ++i) {
        char key[256];
        if (llama_model_meta_key_by_index(s->model, i, key, sizeof(key)) < 0) continue;
        if (std::strcmp(key, "tokenizer.chat_template") == 0) continue;  // already above, possibly long
        const int32_t n = llama_model_meta_val_str_by_index(s->model, i, buf, sizeof(buf));
        if (n < 0) continue;
        kv.emplace_back(std::string("gguf.") + key);
        kv.emplace_back(buf);
    }
    return to_string_array(env, kv);
}

} // extern "C"
