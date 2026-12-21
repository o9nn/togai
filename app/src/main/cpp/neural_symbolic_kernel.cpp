/**
 * Neural-Symbolic Kernel Implementation
 *
 * Every operation builds a ggml compute graph from ggml ops (mul_mat, tanh, soft_max, mul, clamp,
 * ...), allocates it with ggml-alloc on the selected ggml backend and runs it with
 * ggml_backend_graph_compute. The backend comes from the ggml backend registry of the linked
 * llama.cpp/ggml build, so only backends that exist in that build can be selected.
 *
 * @file neural_symbolic_kernel.cpp
 * @brief Implementation of neural-symbolic kernel operations on ggml
 */

#include "neural_symbolic_kernel.h"

#include <algorithm>
#include <cmath>
#include <cstdlib>
#include <cstring>
#include <string>
#include <thread>
#include <vector>

#include "ggml.h"
#include "ggml-alloc.h"
#include "ggml-backend.h"
#include "native_common.h"

#define TAG "NSK"

namespace {

constexpr int D = NSK_MIN_TENSOR_DIMS;  // the cognitive signature: modality, depth, context, salience, autonomy

thread_local std::string g_last_error;

ggml_backend_t backend_of(const nsk_context_t * ctx) { return static_cast<ggml_backend_t>(ctx->backend_ctx); }
ggml_gallocr_t galloc_of(const nsk_context_t * ctx) { return static_cast<ggml_gallocr_t>(ctx->ggml_ctx); }

/** Registry name of a non-CPU backend type. */
const char * registry_name(nsk_backend_t backend) {
    switch (backend) {
        case NSK_BACKEND_OPENCL:  return "OpenCL";
        case NSK_BACKEND_VULKAN:  return "Vulkan";
        case NSK_BACKEND_HEXAGON: return "HTP";
        default:                  return nullptr;
    }
}

std::string registered_backends() {
    std::string names;
    for (size_t i = 0; i < ggml_backend_reg_count(); ++i) {
        if (!names.empty()) names += ", ";
        names += ggml_backend_reg_name(ggml_backend_reg_get(i));
    }
    return names.empty() ? std::string("none") : names;
}

/**
 * One graph evaluation: a no_alloc ggml context holding the tensor/graph metadata; tensor data
 * lives in the backend buffer allocated by the context's gallocr.
 */
class graph_run {
public:
    graph_run(nsk_context_t * kctx, size_t max_nodes) : kctx_(kctx) {
        const size_t graph_size = std::max<size_t>(GGML_DEFAULT_GRAPH_SIZE, max_nodes);
        ggml_init_params params = {
            /*.mem_size   =*/ ggml_tensor_overhead() * graph_size + ggml_graph_overhead_custom(graph_size, false),
            /*.mem_buffer =*/ nullptr,
            /*.no_alloc   =*/ true,
        };
        ctx_ = ggml_init(params);
        if (ctx_ != nullptr) gf_ = ggml_new_graph_custom(ctx_, graph_size, false);
    }
    ~graph_run() { if (ctx_ != nullptr) ggml_free(ctx_); }
    graph_run(const graph_run &) = delete;
    graph_run & operator=(const graph_run &) = delete;

    bool ok() const { return ctx_ != nullptr && gf_ != nullptr; }
    ggml_context * ctx() { return ctx_; }

    /** New F32 input of [n] values (row vector), or [cols x rows] for a matrix. */
    ggml_tensor * input(int64_t n) {
        ggml_tensor * t = ggml_new_tensor_1d(ctx_, GGML_TYPE_F32, n);
        ggml_set_input(t);
        inputs_.push_back(t);
        return t;
    }
    ggml_tensor * input_matrix(int64_t cols, int64_t rows) {
        ggml_tensor * t = ggml_new_tensor_2d(ctx_, GGML_TYPE_F32, cols, rows);
        ggml_set_input(t);
        inputs_.push_back(t);
        return t;
    }
    void output(ggml_tensor * t) {
        ggml_set_output(t);
        ggml_build_forward_expand(gf_, t);
    }

    /** Allocates the graph on the backend; inputs can be written afterwards. */
    bool allocate() { return ggml_gallocr_alloc_graph(galloc_of(kctx_), gf_); }

    static void set(ggml_tensor * t, const float * data) { ggml_backend_tensor_set(t, data, 0, ggml_nbytes(t)); }
    static void get(const ggml_tensor * t, float * out) { ggml_backend_tensor_get(t, out, 0, ggml_nbytes(t)); }

    bool compute() { return ggml_backend_graph_compute(backend_of(kctx_), gf_) == GGML_STATUS_SUCCESS; }

private:
    nsk_context_t * kctx_;
    ggml_context * ctx_ = nullptr;
    ggml_cgraph * gf_ = nullptr;
    std::vector<ggml_tensor *> inputs_;
};

/** The D x D matrix of [weights] (row-major), zero-padded when shorter. */
std::vector<float> square_weights(const nsk_tensor_t * weights) {
    std::vector<float> w(D * D, 0.0f);
    std::copy_n(weights->data, std::min<size_t>(weights->size, w.size()), w.begin());
    return w;
}

int check_single(const nsk_context_t * ctx, const nsk_tensor_t * input, const nsk_tensor_t * weights, const nsk_tensor_t * output) {
    if (!nsk_is_initialized(ctx)) return NSK_ERROR_INIT;
    if (input == nullptr || weights == nullptr || output == nullptr || input->data == nullptr || output->data == nullptr) return NSK_ERROR_INVALID;
    if (input->size < static_cast<size_t>(D) || output->size < input->size) return NSK_ERROR_INVALID;
    if (weights->size > 0 && weights->data == nullptr) return NSK_ERROR_INVALID;
    return NSK_SUCCESS;
}

int check_batch(const nsk_context_t * ctx, const nsk_batch_t * batch, const nsk_batch_t * output) {
    if (!nsk_is_initialized(ctx)) return NSK_ERROR_INIT;
    if (batch == nullptr || output == nullptr || batch->count == 0 || batch->count != output->count) return NSK_ERROR_INVALID;
    for (size_t i = 0; i < batch->count; ++i) {
        const nsk_tensor_t * in = batch->tensors[i];
        const nsk_tensor_t * out = output->tensors[i];
        if (in == nullptr || out == nullptr || in->size < static_cast<size_t>(D) || out->size < in->size) return NSK_ERROR_INVALID;
    }
    return NSK_SUCCESS;
}

void pass_through_tail(const nsk_tensor_t * input, nsk_tensor_t * output) {
    for (size_t i = D; i < input->size; ++i) output->data[i] = input->data[i];
}

} // namespace

// --------------------------------------------------------------------------------------------
// Context
// --------------------------------------------------------------------------------------------

nsk_context_t * nsk_init(nsk_backend_t backend) {
    g_last_error.clear();
    if (!togai::ensure_cpu_backend()) {
        g_last_error = "no ggml CPU backend could be loaded";
        return nullptr;
    }

    ggml_backend_t be = nullptr;
    if (backend == NSK_BACKEND_CPU) {
        be = ggml_backend_init_by_type(GGML_BACKEND_DEVICE_TYPE_CPU, nullptr);
        if (be == nullptr) g_last_error = "the ggml CPU backend failed to initialise";
    } else {
        const char * name = registry_name(backend);
        if (name == nullptr) {
            g_last_error = "unknown backend type " + std::to_string(static_cast<int>(backend));
            return nullptr;
        }
        ggml_backend_reg_t reg = ggml_backend_reg_by_name(name);
        if (reg == nullptr || ggml_backend_reg_dev_count(reg) == 0) {
            g_last_error = std::string("ggml backend ") + name + " is not available in this build (registered backends: " +
                           registered_backends() + ")";
            return nullptr;
        }
        be = ggml_backend_dev_init(ggml_backend_reg_dev_get(reg, 0), nullptr);
        if (be == nullptr) g_last_error = std::string("ggml backend ") + name + " failed to initialise";
    }
    if (be == nullptr) return nullptr;

    // CPU threads: the CPU backend exposes its thread setter through the registry
    ggml_backend_dev_t dev = ggml_backend_get_device(be);
    ggml_backend_reg_t reg = dev != nullptr ? ggml_backend_dev_backend_reg(dev) : nullptr;
    if (reg != nullptr) {
        auto set_threads = reinterpret_cast<ggml_backend_set_n_threads_t>(
            ggml_backend_reg_get_proc_address(reg, "ggml_backend_set_n_threads"));
        if (set_threads != nullptr) {
            const unsigned hw = std::thread::hardware_concurrency();
            set_threads(be, static_cast<int>(std::max(1u, std::min(hw == 0 ? 2u : hw, 4u))));
        }
    }

    ggml_gallocr_t galloc = ggml_gallocr_new(ggml_backend_get_default_buffer_type(be));
    if (galloc == nullptr) {
        ggml_backend_free(be);
        g_last_error = "could not create the ggml graph allocator";
        return nullptr;
    }

    auto * ctx = static_cast<nsk_context_t *>(calloc(1, sizeof(nsk_context_t)));
    if (ctx == nullptr) {
        ggml_gallocr_free(galloc);
        ggml_backend_free(be);
        g_last_error = "out of memory";
        return nullptr;
    }
    ctx->backend = backend;
    ctx->backend_ctx = be;
    ctx->ggml_ctx = galloc;
    ctx->max_tensor_size = 1024 * 1024;
    ctx->memory_pool_size = 0;  // grown on demand by ggml-alloc
    ctx->initialized = true;
    TOGAI_LOG(TOGAI_INFO, TAG, "neural-symbolic kernel on ggml backend %s", ggml_backend_name(be));
    return ctx;
}

void nsk_shutdown(nsk_context_t * ctx) {
    if (ctx == nullptr) return;
    if (ctx->ggml_ctx != nullptr) ggml_gallocr_free(galloc_of(ctx));
    if (ctx->backend_ctx != nullptr) ggml_backend_free(backend_of(ctx));
    ctx->initialized = false;
    free(ctx);
}

bool nsk_is_initialized(const nsk_context_t * ctx) {
    return ctx != nullptr && ctx->initialized && ctx->backend_ctx != nullptr && ctx->ggml_ctx != nullptr;
}

const char * nsk_last_error(void) { return g_last_error.c_str(); }

const char * nsk_backend_name(const nsk_context_t * ctx) {
    return nsk_is_initialized(ctx) ? ggml_backend_name(backend_of(ctx)) : nullptr;
}

// --------------------------------------------------------------------------------------------
// Single-tensor operations
// --------------------------------------------------------------------------------------------

int nsk_forward_pass(nsk_context_t * ctx, const nsk_tensor_t * input, const nsk_tensor_t * weights, nsk_tensor_t * output) {
    int rc = check_single(ctx, input, weights, output);
    if (rc != NSK_SUCCESS) return rc;
    graph_run run(ctx, 16);
    if (!run.ok()) return NSK_ERROR_MEMORY;
    ggml_tensor * x = run.input(D);
    ggml_tensor * w = run.input_matrix(D, D);           // ne0 = column, ne1 = row of W
    ggml_tensor * y = ggml_tanh(run.ctx(), ggml_mul_mat(run.ctx(), w, x));  // (W x)_i = sum_j W[i][j] x[j]
    run.output(y);
    if (!run.allocate()) return NSK_ERROR_MEMORY;
    const std::vector<float> wm = square_weights(weights);
    graph_run::set(x, input->data);
    graph_run::set(w, wm.data());
    if (!run.compute()) return NSK_ERROR_COMPUTE;
    graph_run::get(y, output->data);
    pass_through_tail(input, output);
    return NSK_SUCCESS;
}

int nsk_backward_pass(nsk_context_t * ctx, const nsk_tensor_t * input, const nsk_tensor_t * weights, nsk_tensor_t * output) {
    int rc = check_single(ctx, input, weights, output);
    if (rc != NSK_SUCCESS) return rc;
    graph_run run(ctx, 16);
    if (!run.ok()) return NSK_ERROR_MEMORY;
    ggml_context * g = run.ctx();
    ggml_tensor * x = run.input(D);
    ggml_tensor * w = run.input_matrix(D, D);
    ggml_tensor * t = ggml_tanh(g, ggml_mul_mat(g, w, x));
    ggml_tensor * dt = ggml_scale_bias(g, ggml_sqr(g, t), -1.0f, 1.0f);       // 1 - tanh^2
    ggml_tensor * wt = ggml_cont(g, ggml_transpose(g, w));
    ggml_tensor * grad = ggml_mul_mat(g, wt, dt);                             // W^T (1 - tanh^2(W x))
    run.output(grad);
    if (!run.allocate()) return NSK_ERROR_MEMORY;
    const std::vector<float> wm = square_weights(weights);
    graph_run::set(x, input->data);
    graph_run::set(w, wm.data());
    if (!run.compute()) return NSK_ERROR_COMPUTE;
    graph_run::get(grad, output->data);
    for (size_t i = D; i < output->size; ++i) output->data[i] = 0.0f;
    return NSK_SUCCESS;
}

int nsk_attention_mechanism(nsk_context_t * ctx, const nsk_tensor_t * input, const nsk_tensor_t * weights, nsk_tensor_t * output) {
    int rc = check_single(ctx, input, weights, output);
    if (rc != NSK_SUCCESS) return rc;
    graph_run run(ctx, 16);
    if (!run.ok()) return NSK_ERROR_MEMORY;
    ggml_context * g = run.ctx();
    ggml_tensor * x = run.input(D);
    ggml_tensor * w = run.input_matrix(D, D);
    ggml_tensor * scores = ggml_scale(g, ggml_mul_mat(g, w, x), 1.0f / std::sqrt(static_cast<float>(D)));
    ggml_tensor * attn = ggml_soft_max(g, scores);
    ggml_tensor * y = ggml_mul(g, x, attn);
    run.output(y);
    if (!run.allocate()) return NSK_ERROR_MEMORY;
    const std::vector<float> wm = square_weights(weights);
    graph_run::set(x, input->data);
    graph_run::set(w, wm.data());
    if (!run.compute()) return NSK_ERROR_COMPUTE;
    graph_run::get(y, output->data);
    pass_through_tail(input, output);
    return NSK_SUCCESS;
}

int nsk_symbolic_reasoning(nsk_context_t * ctx, const nsk_tensor_t * input, const nsk_tensor_t * weights, nsk_tensor_t * output) {
    int rc = check_single(ctx, input, weights, output);
    if (rc != NSK_SUCCESS) return rc;
    graph_run run(ctx, 16);
    if (!run.ok()) return NSK_ERROR_MEMORY;
    ggml_context * g = run.ctx();
    ggml_tensor * truth = run.input(D);
    ggml_tensor * conf = run.input(D);
    ggml_tensor * rule = run.input(D);
    ggml_tensor * y = ggml_clamp(g, ggml_mul(g, ggml_mul(g, truth, conf), rule), 0.0f, 1.0f);
    run.output(y);
    if (!run.allocate()) return NSK_ERROR_MEMORY;
    float c[D];
    float r[D];
    for (int i = 0; i < D; ++i) {
        c[i] = static_cast<size_t>(i + 1) < input->size ? input->data[i + 1] : 0.5f;
        r[i] = static_cast<size_t>(i) < weights->size ? weights->data[i] : 1.0f;
    }
    graph_run::set(truth, input->data);
    graph_run::set(conf, c);
    graph_run::set(rule, r);
    if (!run.compute()) return NSK_ERROR_COMPUTE;
    graph_run::get(y, output->data);
    pass_through_tail(input, output);
    return NSK_SUCCESS;
}

// --------------------------------------------------------------------------------------------
// Batch operations
// --------------------------------------------------------------------------------------------

int nsk_parallel_inference(nsk_context_t * ctx, const nsk_batch_t * batch, nsk_batch_t * output) {
    int rc = check_batch(ctx, batch, output);
    if (rc != NSK_SUCCESS) return rc;
    graph_run run(ctx, 4 * batch->count + 16);
    if (!run.ok()) return NSK_ERROR_MEMORY;
    std::vector<ggml_tensor *> xs, ys;
    for (size_t i = 0; i < batch->count; ++i) {
        ggml_tensor * x = run.input(static_cast<int64_t>(batch->tensors[i]->size));
        ggml_tensor * y = ggml_tanh(run.ctx(), x);
        run.output(y);
        xs.push_back(x);
        ys.push_back(y);
    }
    if (!run.allocate()) return NSK_ERROR_MEMORY;
    for (size_t i = 0; i < batch->count; ++i) graph_run::set(xs[i], batch->tensors[i]->data);
    if (!run.compute()) return NSK_ERROR_COMPUTE;
    for (size_t i = 0; i < batch->count; ++i) graph_run::get(ys[i], output->tensors[i]->data);
    return NSK_SUCCESS;
}

int nsk_sequential_processing(nsk_context_t * ctx, const nsk_batch_t * batch, nsk_batch_t * output) {
    int rc = check_batch(ctx, batch, output);
    if (rc != NSK_SUCCESS) return rc;
    graph_run run(ctx, 8 * batch->count + 16);
    if (!run.ok()) return NSK_ERROR_MEMORY;
    ggml_context * g = run.ctx();
    std::vector<ggml_tensor *> heads, tails, y_heads, y_tails;
    ggml_tensor * state = nullptr;  // s_0 = 0
    for (size_t i = 0; i < batch->count; ++i) {
        const int64_t n = static_cast<int64_t>(batch->tensors[i]->size);
        ggml_tensor * head = run.input(D);
        ggml_tensor * z = state == nullptr ? head : ggml_add(g, head, ggml_scale(g, state, 0.5f));
        ggml_tensor * y = ggml_tanh(g, z);
        run.output(y);
        state = y;
        heads.push_back(head);
        y_heads.push_back(y);
        if (n > D) {
            ggml_tensor * tail = run.input(n - D);
            ggml_tensor * yt = ggml_tanh(g, tail);
            run.output(yt);
            tails.push_back(tail);
            y_tails.push_back(yt);
        } else {
            tails.push_back(nullptr);
            y_tails.push_back(nullptr);
        }
    }
    if (!run.allocate()) return NSK_ERROR_MEMORY;
    for (size_t i = 0; i < batch->count; ++i) {
        graph_run::set(heads[i], batch->tensors[i]->data);
        if (tails[i] != nullptr) graph_run::set(tails[i], batch->tensors[i]->data + D);
    }
    if (!run.compute()) return NSK_ERROR_COMPUTE;
    for (size_t i = 0; i < batch->count; ++i) {
        graph_run::get(y_heads[i], output->tensors[i]->data);
        if (y_tails[i] != nullptr) graph_run::get(y_tails[i], output->tensors[i]->data + D);
    }
    return NSK_SUCCESS;
}

int nsk_attention_pooling(nsk_context_t * ctx, const nsk_batch_t * batch, nsk_batch_t * output) {
    int rc = check_batch(ctx, batch, output);
    if (rc != NSK_SUCCESS) return rc;
    graph_run run(ctx, 4 * batch->count + 16);
    if (!run.ok()) return NSK_ERROR_MEMORY;
    ggml_context * g = run.ctx();
    const int64_t count = static_cast<int64_t>(batch->count);
    ggml_tensor * salience = run.input(count);
    ggml_tensor * attn = ggml_soft_max(g, salience);   // a_k = softmax_k(x_k[3])
    std::vector<ggml_tensor *> xs, ys;
    for (int64_t i = 0; i < count; ++i) {
        ggml_tensor * x = run.input(static_cast<int64_t>(batch->tensors[i]->size));
        ggml_tensor * a_i = ggml_view_1d(g, attn, 1, static_cast<size_t>(i) * sizeof(float));
        ggml_tensor * y = ggml_mul(g, x, a_i);         // broadcast the scalar weight over x_k
        run.output(y);
        xs.push_back(x);
        ys.push_back(y);
    }
    if (!run.allocate()) return NSK_ERROR_MEMORY;
    std::vector<float> s(static_cast<size_t>(count));
    for (int64_t i = 0; i < count; ++i) s[static_cast<size_t>(i)] = batch->tensors[i]->data[3];  // salience dimension
    graph_run::set(salience, s.data());
    for (int64_t i = 0; i < count; ++i) graph_run::set(xs[static_cast<size_t>(i)], batch->tensors[i]->data);
    if (!run.compute()) return NSK_ERROR_COMPUTE;
    for (int64_t i = 0; i < count; ++i) graph_run::get(ys[static_cast<size_t>(i)], output->tensors[i]->data);
    return NSK_SUCCESS;
}

// --------------------------------------------------------------------------------------------
// Tensor utilities
// --------------------------------------------------------------------------------------------

nsk_tensor_t * nsk_tensor_alloc(size_t size, size_t dims) {
    if (size == 0 || dims == 0) return nullptr;
    auto * tensor = static_cast<nsk_tensor_t *>(malloc(sizeof(nsk_tensor_t)));
    if (tensor == nullptr) return nullptr;
    tensor->data = static_cast<float *>(calloc(size, sizeof(float)));
    if (tensor->data == nullptr) {
        free(tensor);
        return nullptr;
    }
    tensor->size = size;
    tensor->dims = dims;
    return tensor;
}

void nsk_tensor_free(nsk_tensor_t * tensor) {
    if (tensor == nullptr) return;
    free(tensor->data);
    free(tensor);
}

nsk_batch_t * nsk_batch_alloc(size_t count) {
    if (count == 0) return nullptr;
    auto * batch = static_cast<nsk_batch_t *>(malloc(sizeof(nsk_batch_t)));
    if (batch == nullptr) return nullptr;
    batch->tensors = static_cast<nsk_tensor_t **>(calloc(count, sizeof(nsk_tensor_t *)));
    if (batch->tensors == nullptr) {
        free(batch);
        return nullptr;
    }
    batch->count = count;
    return batch;
}

void nsk_batch_free(nsk_batch_t * batch) {
    if (batch == nullptr) return;
    if (batch->tensors != nullptr) {
        for (size_t i = 0; i < batch->count; ++i) nsk_tensor_free(batch->tensors[i]);
        free(batch->tensors);
    }
    free(batch);
}

const char * nsk_get_error_string(int error_code) {
    switch (error_code) {
        case NSK_SUCCESS:        return "Success";
        case NSK_ERROR_INIT:     return "Kernel not initialized";
        case NSK_ERROR_INVALID:  return "Invalid parameters (tensors need at least 5 values)";
        case NSK_ERROR_MEMORY:   return "Memory allocation failed";
        case NSK_ERROR_BACKEND:  return "Backend error";
        case NSK_ERROR_COMPUTE:  return "ggml graph computation failed";
        default:                 return "Unknown error";
    }
}
