#include <jni.h>
#include <android/log.h>

#include <algorithm>
#include <cstdint>
#include <cstdio>
#include <mutex>
#include <string>
#include <vector>

#include "llama.h"
#include "mtmd.h"
#include "mtmd-helper.h"

#define TAG "NoorVlmJni"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {

struct VlmSession {
    llama_model * model = nullptr;
    llama_context * ctx = nullptr;
    mtmd_context * mctx = nullptr;
    const llama_vocab * vocab = nullptr;
    int n_batch = 512;
    std::mutex mutex;

    ~VlmSession() {
        if (mctx) mtmd_free(mctx);
        if (ctx) llama_free(ctx);
        if (model) llama_model_free(model);
    }
};

std::string jstring_to_std(JNIEnv * env, jstring s) {
    if (!s) return {};
    const char * chars = env->GetStringUTFChars(s, nullptr);
    if (!chars) return {};
    std::string out(chars);
    env->ReleaseStringUTFChars(s, chars);
    return out;
}

std::string build_smolvlm_prompt(const std::string & user_prompt) {
    // SmolVLM / ChatML-style instruction with the default media marker.
    const char * marker = mtmd_default_marker();
    return std::string("<|im_start|>User:") + marker + user_prompt + "<end_of_utterance>\nAssistant:";
}

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_noor_app_SmolVlmEngine_nativeInit(
    JNIEnv * env,
    jclass /* clazz */,
    jstring jModelPath,
    jstring jMmprojPath,
    jint nThreads
) {
    llama_backend_init();

    const std::string model_path = jstring_to_std(env, jModelPath);
    const std::string mmproj_path = jstring_to_std(env, jMmprojPath);

    llama_model_params mparams = llama_model_default_params();
    llama_model * model = llama_model_load_from_file(model_path.c_str(), mparams);
    if (!model) {
        LOGE("Failed to load model: %s", model_path.c_str());
        return 0;
    }

    const int threads = std::max(1, static_cast<int>(nThreads));
    llama_context_params cparams = llama_context_default_params();
    cparams.n_ctx = 2048;
    cparams.n_batch = 512;
    cparams.n_threads = threads;
    cparams.n_threads_batch = threads;

    llama_context * ctx = llama_init_from_model(model, cparams);
    if (!ctx) {
        LOGE("Failed to create llama context");
        llama_model_free(model);
        return 0;
    }

    mtmd_context_params mtmd_params = mtmd_context_params_default();
    mtmd_params.use_gpu = false;
    mtmd_params.n_threads = threads;

    mtmd_context * mctx = mtmd_init_from_file(mmproj_path.c_str(), model, mtmd_params);
    if (!mctx) {
        LOGE("Failed to load mmproj: %s", mmproj_path.c_str());
        llama_free(ctx);
        llama_model_free(model);
        return 0;
    }

    auto * session = new VlmSession();
    session->model = model;
    session->ctx = ctx;
    session->mctx = mctx;
    session->vocab = llama_model_get_vocab(model);
    session->n_batch = static_cast<int>(cparams.n_batch);

    LOGI("SmolVLM initialized with %d threads", threads);
    return reinterpret_cast<jlong>(session);
}

JNIEXPORT void JNICALL
Java_com_noor_app_SmolVlmEngine_nativeRelease(
    JNIEnv * /* env */,
    jclass /* clazz */,
    jlong handle
) {
    if (handle != 0) {
        delete reinterpret_cast<VlmSession *>(handle);
    }
}

JNIEXPORT jstring JNICALL
Java_com_noor_app_SmolVlmEngine_nativeDescribeJpeg(
    JNIEnv * env,
    jobject thiz,
    jlong handle,
    jbyteArray jJpegBytes,
    jstring jPrompt,
    jint maxTokens
) {
    auto report_progress = [&](const char * msg) {
        jclass cls = env->GetObjectClass(thiz);
        if (!cls) return;
        jmethodID mid = env->GetMethodID(cls, "onNativeProgress", "(Ljava/lang/String;)V");
        if (mid) {
            jstring jmsg = env->NewStringUTF(msg);
            env->CallVoidMethod(thiz, mid, jmsg);
            env->DeleteLocalRef(jmsg);
        }
        env->DeleteLocalRef(cls);
    };

    if (handle == 0 || !jJpegBytes) {
        return env->NewStringUTF("");
    }

    auto * session = reinterpret_cast<VlmSession *>(handle);
    std::lock_guard<std::mutex> lock(session->mutex);

    const jsize len = env->GetArrayLength(jJpegBytes);
    if (len <= 0) {
        return env->NewStringUTF("");
    }

    std::vector<unsigned char> jpeg_buf(static_cast<size_t>(len));
    env->GetByteArrayRegion(
        jJpegBytes,
        0,
        len,
        reinterpret_cast<jbyte *>(jpeg_buf.data())
    );

    const std::string prompt = build_smolvlm_prompt(jstring_to_std(env, jPrompt));

    // Clear KV cache from previous frame
    llama_memory_clear(llama_get_memory(session->ctx), true);

    report_progress("1/4 Decoding JPEG...");
    LOGI("Step 1: decoding JPEG (%d bytes)", len);
    mtmd_helper_bitmap_wrapper bmp_wrap = mtmd_helper_bitmap_init_from_buf(
        session->mctx,
        jpeg_buf.data(),
        jpeg_buf.size(),
        false,
        mtmd_helper_init_opt_default()
    );
    if (bmp_wrap.video_ctx) {
        mtmd_helper_video_free(bmp_wrap.video_ctx);
    }
    mtmd_bitmap * bitmap = bmp_wrap.bitmap;
    if (!bitmap) {
        LOGE("Failed to decode JPEG buffer (%d bytes)", len);
        report_progress("Error: JPEG decode failed");
        return env->NewStringUTF("");
    }

    mtmd_input_chunks * chunks = mtmd_input_chunks_init();
    mtmd_input_text input_text = {};
    input_text.text = prompt.c_str();
    input_text.text_len = prompt.size();
    input_text.add_special = true;
    input_text.parse_special = true;

    const mtmd_bitmap * bitmaps[1] = { bitmap };
    report_progress("2/4 Tokenizing image + prompt...");
    LOGI("Step 2: mtmd_tokenize");
    const int32_t tok_rc = mtmd_tokenize(session->mctx, chunks, &input_text, bitmaps, 1);
    mtmd_bitmap_free(bitmap);

    if (tok_rc != 0) {
        LOGE("mtmd_tokenize failed: %d", tok_rc);
        report_progress("Error: mtmd_tokenize failed");
        mtmd_input_chunks_free(chunks);
        return env->NewStringUTF("");
    }

    const size_t n_img_tokens = mtmd_helper_get_n_tokens(chunks);
    char stage3[96];
    snprintf(stage3, sizeof(stage3), "3/4 Vision (%zu tokens)...", n_img_tokens);
    report_progress(stage3);
    LOGI("Step 3: mtmd_helper_eval_chunks (%zu tokens)", n_img_tokens);
    llama_pos new_n_past = 0;
    const int32_t eval_rc = mtmd_helper_eval_chunks(
        session->mctx,
        session->ctx,
        chunks,
        0,                  // n_past
        0,                  // seq_id
        session->n_batch,   // n_batch
        true,               // logits_last
        &new_n_past
    );
    mtmd_input_chunks_free(chunks);

    if (eval_rc != 0) {
        LOGE("mtmd_helper_eval_chunks failed: %d", eval_rc);
        report_progress("Error: vision eval failed");
        return env->NewStringUTF("");
    }
    LOGI("Vision + prompt eval done, new_n_past=%d", static_cast<int>(new_n_past));

    auto sparams = llama_sampler_chain_default_params();
    llama_sampler * sampler = llama_sampler_chain_init(sparams);
    llama_sampler_chain_add(sampler, llama_sampler_init_greedy());

    llama_batch_ext * batch = llama_batch_ext_init(session->ctx);
    if (!batch) {
        LOGE("llama_batch_ext_init failed");
        report_progress("Error: batch init failed");
        llama_sampler_free(sampler);
        return env->NewStringUTF("");
    }

    std::string response;
    llama_pos n_past = new_n_past;
    const int limit = std::max(8, static_cast<int>(maxTokens));
    report_progress("4/4 Generating text...");
    LOGI("Step 4: generating tokens (limit=%d)", limit);

    for (int i = 0; i < limit; ++i) {
        const llama_token token = llama_sampler_sample(sampler, session->ctx, -1);
        if (llama_vocab_is_eog(session->vocab, token)) {
            break;
        }

        char piece[256];
        const int n = llama_token_to_piece(session->vocab, token, piece, sizeof(piece), 0, true);
        if (n > 0) {
            response.append(piece, static_cast<size_t>(n));
        }

        llama_batch_ext_clear(batch);
        const int32_t idx = llama_batch_ext_add_token(batch, 0, token);
        if (idx < 0 ||
            !llama_batch_ext_set_pos(batch, idx, &n_past) ||
            !llama_batch_ext_set_output_logits(batch, idx, true) ||
            llama_process(session->ctx, LLAMA_PROCESS_TYPE_DECODE, batch) != 0) {
            LOGE("llama_process failed during generation");
            break;
        }
        ++n_past;
    }

    llama_batch_ext_free(batch);
    llama_sampler_free(sampler);
    LOGI("Step 5: done -> %s", response.c_str());
    return env->NewStringUTF(response.c_str());
}

} // extern "C"
