package org.ninecog.cognitive.types

/**
 * Type-safe identifiers for cognitive system components
 * 
 * Using inline value classes to provide type safety without runtime overhead.
 * Prevents mixing different types of IDs and catches errors at compile time.
 */

/**
 * Type-safe identifier for atoms in the hypergraph
 */
@JvmInline
value class AtomId(val value: String) {
    init {
        require(value.isNotBlank()) { "AtomId cannot be blank" }
    }
    
    override fun toString(): String = value
    
    /** Factory for [AtomId]. */
    companion object {
        fun generate(prefix: String = "atom"): AtomId {
            return AtomId("${prefix}_${System.currentTimeMillis()}_${(0..9999).random()}")
        }
    }
}

/**
 * Type-safe identifier for tasks in the ECAN scheduler
 */
@JvmInline
value class TaskId(val value: String) {
    init {
        require(value.isNotBlank()) { "TaskId cannot be blank" }
    }
    
    override fun toString(): String = value
    
    /** Factory for [TaskId]. */
    companion object {
        fun generate(): TaskId {
            return TaskId("task_${System.currentTimeMillis()}_${(0..9999).random()}")
        }
    }
}

/**
 * Type-safe identifier for hyperlinks
 */
@JvmInline
value class LinkId(val value: String) {
    init {
        require(value.isNotBlank()) { "LinkId cannot be blank" }
    }
    
    override fun toString(): String = value
    
    /** Factory for [LinkId]. */
    companion object {
        fun generate(linkType: String = "link"): LinkId {
            return LinkId("${linkType}_${System.currentTimeMillis()}_${(0..9999).random()}")
        }
    }
}

/**
 * Type-safe identifier for cognitive agents
 */
@JvmInline
value class AgentId(val value: String) {
    init {
        require(value.isNotBlank()) { "AgentId cannot be blank" }
    }
    
    override fun toString(): String = value
    
    /** Factory for [AgentId]. */
    companion object {
        fun generate(agentName: String): AgentId {
            return AgentId("agent_${agentName}_${System.currentTimeMillis()}")
        }
    }
}

/**
 * Type-safe identifier for conversation sessions
 */
@JvmInline
value class SessionId(val value: String) {
    init {
        require(value.isNotBlank()) { "SessionId cannot be blank" }
    }
    
    override fun toString(): String = value
    
    /** Factory for [SessionId]. */
    companion object {
        fun generate(): SessionId {
            return SessionId("session_${System.currentTimeMillis()}_${(0..9999).random()}")
        }
    }
}

/**
 * Type-safe identifier for cognitive clusters
 */
@JvmInline
value class ClusterId(val value: String) {
    init {
        require(value.isNotBlank()) { "ClusterId cannot be blank" }
    }
    
    override fun toString(): String = value
    
    /** Factory for [ClusterId]. */
    companion object {
        fun generate(baseAtomId: String): ClusterId {
            return ClusterId("cluster_${baseAtomId}_${System.currentTimeMillis()}")
        }
    }
}

/**
 * Result type for operations that can succeed or fail
 */
sealed interface OperationResult<out T> {
    /** Successful result carrying [value]. */
    data class Success<T>(val value: T) : OperationResult<T>
    /** Failed result carrying an [OperationError]. */
    data class Failure(val error: OperationError) : OperationResult<Nothing>
    
    /** True if this is a [Success]. */
    fun isSuccess(): Boolean = this is Success
    /** True if this is a [Failure]. */
    fun isFailure(): Boolean = this is Failure
    
    /** Returns the success value, or null on failure. */
    fun getOrNull(): T? = when (this) {
        is Success -> value
        is Failure -> null
    }
    
    /**
     * Returns the success value.
     *
     * @throws OperationException wrapping the error on failure.
     */
    fun getOrThrow(): T = when (this) {
        is Success -> value
        is Failure -> throw OperationException(error)
    }
}

// Declared as top-level extension functions rather than interface members:
// `inline` is not permitted on virtual (open) interface members in Kotlin,
// since inlining requires the exact body to be known at the call site.
// Call-site syntax (e.g. `result.map { ... }`) is unaffected by this move.

/** Transforms the success value with [transform]; a failure is returned unchanged. */
inline fun <T, R> OperationResult<T>.map(transform: (T) -> R): OperationResult<R> = when (this) {
    is OperationResult.Success -> OperationResult.Success(transform(value))
    is OperationResult.Failure -> this
}

/** Runs [action] with the value if this is a success, then returns this result. */
inline fun <T> OperationResult<T>.onSuccess(action: (T) -> Unit): OperationResult<T> {
    if (this is OperationResult.Success) action(value)
    return this
}

/** Runs [action] with the error if this is a failure, then returns this result. */
inline fun <T> OperationResult<T>.onFailure(action: (OperationError) -> Unit): OperationResult<T> {
    if (this is OperationResult.Failure) action(error)
    return this
}

/**
 * Structured error information for operations
 */
data class OperationError(
    val code: ErrorCode,
    val message: String,
    val cause: Throwable? = null,
    val context: Map<String, Any> = emptyMap()
) {
    override fun toString(): String {
        return "OperationError(code=$code, message='$message', context=$context)"
    }
}

/**
 * Error codes for cognitive operations
 */
enum class ErrorCode {
    // Hypergraph errors
    ATOM_NOT_FOUND,
    ATOM_ALREADY_EXISTS,
    INVALID_ATOM_TYPE,
    LINK_CREATION_FAILED,
    
    // ECAN errors
    INSUFFICIENT_RESOURCES,
    TASK_EXECUTION_FAILED,
    INVALID_PRIORITY,
    SCHEDULER_OVERLOAD,
    
    // Tensor errors
    INVALID_TENSOR_DIMENSIONS,
    TENSOR_COMPUTATION_FAILED,
    
    // Integration errors
    VERIFICATION_FAILED,
    CONSISTENCY_CHECK_FAILED,
    STATE_CAPTURE_FAILED,
    
    // General errors
    INVALID_INPUT,
    INTERNAL_ERROR,
    TIMEOUT,
    UNKNOWN_ERROR
}

/**
 * Exception for operation failures
 */
class OperationException(val error: OperationError) : Exception(error.message, error.cause) {
    override fun toString(): String = "OperationException: $error"
}

/**
 * Extension functions for working with results
 */
fun <T> T.asSuccess(): OperationResult<T> = OperationResult.Success(this)

/** Wraps this error in an [OperationResult.Failure]. */
fun OperationError.asFailure(): OperationResult<Nothing> = OperationResult.Failure(this)

/**
 * Converts a Kotlin [Result]; any exception becomes an [ErrorCode.INTERNAL_ERROR] failure with the exception as its cause.
 */
fun <T> Result<T>.toOperationResult(): OperationResult<T> = fold(
    onSuccess = { it.asSuccess() },
    onFailure = { 
        OperationError(
            code = ErrorCode.INTERNAL_ERROR,
            message = it.message ?: "Unknown error",
            cause = it
        ).asFailure()
    }
)
