/**
 * Neural-Symbolic Kernel for ggml-based Cognitive Computation
 *
 * Every operation is built as a ggml compute graph (ggml_mul_mat, ggml_tanh, ggml_soft_max, ...)
 * and executed on a ggml backend (the ggml CPU backend of the linked llama.cpp/ggml build).
 * Cognitive tensors use the signature [atoms, confidence, features] mapped to
 * [modality, depth, context, salience, autonomy_index]; the operations act on those first
 * NSK_MIN_TENSOR_DIMS (5) values, further values are passed through unless stated otherwise.
 * 
 * @file neural_symbolic_kernel.h
 * @brief Header for neural-symbolic kernel operations
 * @author OpenCog Kernel Team
 * @date 2024
 */

#ifndef NEURAL_SYMBOLIC_KERNEL_H
#define NEURAL_SYMBOLIC_KERNEL_H

#include <stdint.h>
#include <stddef.h>
#include <stdbool.h>

#ifdef __cplusplus
extern "C" {
#endif

// Version information
#define NSK_VERSION_MAJOR 1
#define NSK_VERSION_MINOR 0
#define NSK_VERSION_PATCH 0

// Tensor dimensions
#define NSK_TENSOR_DIMS 9
#define NSK_MIN_TENSOR_DIMS 5

// Backend types
typedef enum {
    NSK_BACKEND_CPU = 0,
    NSK_BACKEND_OPENCL = 1,
    NSK_BACKEND_VULKAN = 2,
    NSK_BACKEND_HEXAGON = 3
} nsk_backend_t;

// Tensor operation types
typedef enum {
    NSK_OP_FORWARD = 0,
    NSK_OP_BACKWARD = 1,
    NSK_OP_ATTENTION = 2,
    NSK_OP_SYMBOLIC_REASONING = 3
} nsk_operation_t;

// Batch operation types
typedef enum {
    NSK_BATCH_PARALLEL = 0,
    NSK_BATCH_SEQUENTIAL = 1,
    NSK_BATCH_ATTENTION_POOLING = 2
} nsk_batch_operation_t;

// Kernel context structure
typedef struct nsk_context {
    nsk_backend_t backend;
    void* ggml_ctx;      // ggml_gallocr_t: graph allocator for the backend's buffer type
    void* backend_ctx;   // ggml_backend_t: the initialised ggml backend
    bool initialized;
    size_t max_tensor_size;
    size_t memory_pool_size;
} nsk_context_t;

// Tensor structure
typedef struct nsk_tensor {
    float* data;
    size_t size;
    size_t dims;
} nsk_tensor_t;

// Batch tensor structure
typedef struct nsk_batch {
    nsk_tensor_t** tensors;
    size_t count;
} nsk_batch_t;

/**
 * Initialize the neural-symbolic kernel
 *
 * Only backends that are registered in the linked ggml build can be initialised (this build has
 * the CPU backend only); any other backend fails and nsk_last_error() says why.
 *
 * @param backend Backend type to use (CPU, OpenCL, Vulkan, Hexagon)
 * @return Context pointer on success, NULL on failure
 */
nsk_context_t* nsk_init(nsk_backend_t backend);

/**
 * Message describing the last nsk_init failure on the calling thread ("" if none).
 */
const char* nsk_last_error(void);

/**
 * Name of the ggml backend a context runs on (e.g. "CPU"), NULL for an invalid context.
 */
const char* nsk_backend_name(const nsk_context_t* ctx);

/**
 * Shutdown and cleanup kernel context
 * 
 * @param ctx Kernel context to cleanup
 */
void nsk_shutdown(nsk_context_t* ctx);

/**
 * Check if kernel is initialized
 * 
 * @param ctx Kernel context
 * @return true if initialized, false otherwise
 */
bool nsk_is_initialized(const nsk_context_t* ctx);

/**
 * Neural-Symbolic Forward Pass
 * 
 * y[0:5] = tanh(W x[0:5]) with W the 5x5 row-major matrix in weights (zero-padded when
 * shorter); y[5:] = x[5:].
 * 
 * @param ctx Kernel context
 * @param input Input tensor [atoms, confidence, features]
 * @param weights Weight tensor for transformation
 * @param output Output tensor (pre-allocated)
 * @return 0 on success, negative error code on failure
 */
int nsk_forward_pass(
    nsk_context_t* ctx,
    const nsk_tensor_t* input,
    const nsk_tensor_t* weights,
    nsk_tensor_t* output
);

/**
 * Neural-Symbolic Backward Pass
 * 
 * Gradient of sum(tanh(W x[0:5])) with respect to x[0:5]:
 * g = W^T (1 - tanh^2(W x)); values beyond index 5 have zero gradient.
 * 
 * @param ctx Kernel context
 * @param input Input tensor
 * @param weights Weight tensor
 * @param output Gradient tensor (pre-allocated)
 * @return 0 on success, negative error code on failure
 */
int nsk_backward_pass(
    nsk_context_t* ctx,
    const nsk_tensor_t* input,
    const nsk_tensor_t* weights,
    nsk_tensor_t* output
);

/**
 * Attention Mechanism
 * 
 * y[0:5] = x[0:5] * softmax(W x[0:5] / sqrt(5)); y[5:] = x[5:].
 * 
 * @param ctx Kernel context
 * @param input Input tensor
 * @param weights Attention weight tensor
 * @param output Output tensor (pre-allocated)
 * @return 0 on success, negative error code on failure
 */
int nsk_attention_mechanism(
    nsk_context_t* ctx,
    const nsk_tensor_t* input,
    const nsk_tensor_t* weights,
    nsk_tensor_t* output
);

/**
 * Symbolic Reasoning
 * 
 * PLN-style truth/confidence product: y[i] = clamp(x[i] * c[i] * w[i], 0, 1) for i < 5, where
 * c[i] = x[i+1] (0.5 past the end) and w[i] = weights[i] (1 when missing); y[5:] = x[5:].
 * 
 * @param ctx Kernel context
 * @param input Input tensor
 * @param weights Logic rule weights
 * @param output Output tensor (pre-allocated)
 * @return 0 on success, negative error code on failure
 */
int nsk_symbolic_reasoning(
    nsk_context_t* ctx,
    const nsk_tensor_t* input,
    const nsk_tensor_t* weights,
    nsk_tensor_t* output
);

/**
 * Parallel Batch Inference
 * 
 * y_k = tanh(x_k) for every tensor of the batch, all in one ggml graph.
 * 
 * @param ctx Kernel context
 * @param batch Input batch of tensors
 * @param output Output batch (pre-allocated)
 * @return 0 on success, negative error code on failure
 */
int nsk_parallel_inference(
    nsk_context_t* ctx,
    const nsk_batch_t* batch,
    nsk_batch_t* output
);

/**
 * Sequential Batch Processing
 * 
 * Recurrence over the batch: s_0 = 0, y_k[0:5] = tanh(x_k[0:5] + 0.5 s_k), s_{k+1} = y_k[0:5];
 * y_k[5:] = tanh(x_k[5:]).
 * 
 * @param ctx Kernel context
 * @param batch Input batch of tensors
 * @param output Output batch (pre-allocated)
 * @return 0 on success, negative error code on failure
 */
int nsk_sequential_processing(
    nsk_context_t* ctx,
    const nsk_batch_t* batch,
    nsk_batch_t* output
);

/**
 * Attention Pooling
 * 
 * a = softmax over the batch of the salience values x_k[3]; y_k = a_k x_k.
 * 
 * @param ctx Kernel context
 * @param batch Input batch of tensors
 * @param output Output batch (pre-allocated)
 * @return 0 on success, negative error code on failure
 */
int nsk_attention_pooling(
    nsk_context_t* ctx,
    const nsk_batch_t* batch,
    nsk_batch_t* output
);

// Tensor utility functions

/**
 * Allocate tensor
 * 
 * @param size Number of elements
 * @param dims Number of dimensions
 * @return Allocated tensor, NULL on failure
 */
nsk_tensor_t* nsk_tensor_alloc(size_t size, size_t dims);

/**
 * Free tensor
 * 
 * @param tensor Tensor to free
 */
void nsk_tensor_free(nsk_tensor_t* tensor);

/**
 * Allocate batch
 * 
 * @param count Number of tensors in batch
 * @return Allocated batch, NULL on failure
 */
nsk_batch_t* nsk_batch_alloc(size_t count);

/**
 * Free batch
 * 
 * @param batch Batch to free
 */
void nsk_batch_free(nsk_batch_t* batch);

// Error codes
#define NSK_SUCCESS           0
#define NSK_ERROR_INIT       -1
#define NSK_ERROR_INVALID    -2
#define NSK_ERROR_MEMORY     -3
#define NSK_ERROR_BACKEND    -4
#define NSK_ERROR_COMPUTE    -5

/**
 * Get error message for error code
 * 
 * @param error_code Error code
 * @return Error message string
 */
const char* nsk_get_error_string(int error_code);

#ifdef __cplusplus
}
#endif

#endif // NEURAL_SYMBOLIC_KERNEL_H
