package org.ninelym.togai.integration

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.ninelym.togai.util.ErrorHandler
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Termux Integration Service for Togai+
 *
 * Runs commands in the Termux app through its `RunCommandService` (the documented
 * `com.termux.RUN_COMMAND` intent). Commands run in a Termux background session; Termux reports
 * stdout, stderr and the exit code back through a [PendingIntent] to [TermuxResultReceiver], so
 * no files are shared between the apps.
 *
 * Requirements on the device, each reported with a clear error when missing:
 * - Termux (F-Droid/GitHub build) installed;
 * - the runtime permission [RUN_COMMAND_PERMISSION] granted to Togai (requested from the
 *   "Device integrations" screen);
 * - `allow-external-apps=true` in `~/.termux/termux.properties` (Termux refuses other apps' commands
 *   otherwise; the error text explains how to set it).
 */
class TermuxIntegrationService internal constructor(
    private val context: Context
) {

    companion object {
        private const val TAG = "TermuxIntegration"

        /** Termux's package name. */
        const val TERMUX_PACKAGE = "com.termux"
        private const val TERMUX_API_PACKAGE = "com.termux.api"
        private const val TERMUX_RUN_COMMAND_SERVICE = "com.termux.app.RunCommandService"
        private const val TERMUX_RUN_COMMAND_ACTION = "com.termux.RUN_COMMAND"
        private const val EXTRA_COMMAND_PATH = "com.termux.RUN_COMMAND_PATH"
        private const val EXTRA_ARGUMENTS = "com.termux.RUN_COMMAND_ARGUMENTS"
        private const val EXTRA_BACKGROUND = "com.termux.RUN_COMMAND_BACKGROUND"
        private const val EXTRA_PENDING_INTENT = "com.termux.RUN_COMMAND_PENDING_INTENT"
        private const val EXTRA_COMMAND_LABEL = "com.termux.RUN_COMMAND_COMMAND_LABEL"
        private const val BASH = "/data/data/com.termux/files/usr/bin/bash"

        /** Dangerous permission Termux requires from apps that send it commands. */
        const val RUN_COMMAND_PERMISSION = "com.termux.permission.RUN_COMMAND"

        /** How long [observeCommandOutput] waits for its command. */
        val STREAM_TIMEOUT: Duration = 60.seconds

        // Result codes
        const val RESULT_SUCCESS = 0
        const val RESULT_TERMUX_NOT_INSTALLED = -1
        const val RESULT_PERMISSION_DENIED = -2
        const val RESULT_TIMEOUT = -3
        const val RESULT_EXECUTION_ERROR = -4
        /** Termux refused the command because `allow-external-apps` is not enabled. */
        const val RESULT_EXTERNAL_APPS_DISABLED = -5

        private val nextExecutionId = AtomicInteger(1)

        @Volatile
        private var instance: TermuxIntegrationService? = null

        /** The app-wide instance (bound to the application context). */
        fun getInstance(context: Context): TermuxIntegrationService {
            return instance ?: synchronized(this) {
                instance ?: TermuxIntegrationService(context.applicationContext).also {
                    instance = it
                }
            }
        }
    }

    /**
     * Result of a command execution
     */
    data class CommandResult(
        val exitCode: Int,
        val stdout: String,
        val stderr: String,
        val executionTimeMs: Long = 0,
        /** True when Termux truncated stdout or stderr (it keeps about 100 KB of each). */
        val truncated: Boolean = false
    ) {
        /** Whether the command ran and exited with status 0. */
        val isSuccess: Boolean get() = exitCode == 0

        /** Human-readable summary of the result. */
        fun toSummary(): String = buildString {
            appendLine("Exit Code: $exitCode")
            if (stdout.isNotBlank()) appendLine("Output: $stdout")
            if (stderr.isNotBlank()) appendLine("Errors: $stderr")
            if (truncated) appendLine("(output truncated by Termux)")
            appendLine("Time: ${executionTimeMs}ms")
        }
    }

    /**
     * Server types that can be hosted
     */
    enum class ServerType(val defaultPort: Int) {
        HTTP(8080),
        WEBSOCKET(8081),
        SSH(8022)
    }

    /**
     * Termux availability status
     */
    data class TermuxStatus(
        val isTermuxInstalled: Boolean,
        val isTermuxApiInstalled: Boolean,
        val termuxVersion: String? = null,
        val hasRunCommandPermission: Boolean = false
    ) {
        /** Whether commands can be sent (Termux:API is optional and not needed for that). */
        val isFullyAvailable: Boolean
            get() = isTermuxInstalled && hasRunCommandPermission
    }

    /**
     * Check Termux availability and permissions
     */
    fun checkTermuxStatus(): TermuxStatus {
        val pm = context.packageManager

        val termuxInfo = try {
            pm.getPackageInfo(TERMUX_PACKAGE, 0)
        } catch (e: PackageManager.NameNotFoundException) {
            null
        }

        val termuxApiInstalled = try {
            pm.getPackageInfo(TERMUX_API_PACKAGE, 0)
            true
        } catch (e: PackageManager.NameNotFoundException) {
            false
        }

        return TermuxStatus(
            isTermuxInstalled = termuxInfo != null,
            isTermuxApiInstalled = termuxApiInstalled,
            termuxVersion = termuxInfo?.versionName,
            hasRunCommandPermission = hasRunCommandPermission()
        )
    }

    /** Whether the user granted [RUN_COMMAND_PERMISSION] to this app. */
    fun hasRunCommandPermission(): Boolean =
        context.checkSelfPermission(RUN_COMMAND_PERMISSION) == PackageManager.PERMISSION_GRANTED

    /**
     * Execute a shell command (`bash -c [command]`) in a Termux background session and wait up to
     * [timeout] for Termux's result.
     *
     * @param command The command to execute
     * @param workingDir Working directory (relative to Termux home, `~/` allowed)
     * @param timeout Maximum time to wait for the result
     * @param background Don't wait: return as soon as Termux accepted the command (exit code 0,
     *   stdout "Command sent to Termux"); its output is discarded
     * @return CommandResult with stdout, stderr, and exit code, or one of the RESULT_* codes
     */
    suspend fun executeCommand(
        command: String,
        workingDir: String? = null,
        timeout: Duration = 30.seconds,
        background: Boolean = false
    ): CommandResult = withContext(Dispatchers.IO) {
        val startTime = System.currentTimeMillis()
        fun failure(code: Int, message: String) =
            CommandResult(code, "", message, System.currentTimeMillis() - startTime)

        if (!checkTermuxStatus().isTermuxInstalled) {
            return@withContext failure(RESULT_TERMUX_NOT_INSTALLED, "Termux is not installed. Install Termux from F-Droid or GitHub.")
        }
        if (!hasRunCommandPermission()) {
            return@withContext failure(
                RESULT_PERMISSION_DENIED,
                "Togai may not run commands in Termux yet: grant \"Run commands in Termux environment\" in Device integrations."
            )
        }

        val fullCommand = if (workingDir != null) "cd ${shellPath(workingDir)} && $command" else command
        val executionId = nextExecutionId.getAndIncrement()
        val pending = if (background) null else TermuxResultReceiver.register(executionId)

        try {
            val intent = Intent(TERMUX_RUN_COMMAND_ACTION).apply {
                setClassName(TERMUX_PACKAGE, TERMUX_RUN_COMMAND_SERVICE)
                putExtra(EXTRA_COMMAND_PATH, BASH)
                putExtra(EXTRA_ARGUMENTS, arrayOf("-c", fullCommand))
                putExtra(EXTRA_BACKGROUND, true)
                putExtra(EXTRA_COMMAND_LABEL, "Togai")
                if (pending != null) putExtra(EXTRA_PENDING_INTENT, resultIntent(executionId))
            }
            try {
                context.startService(intent)
            } catch (e: IllegalStateException) {
                // Not allowed to start a service from the background: Termux promotes itself to foreground
                context.startForegroundService(intent)
            }
            ErrorHandler.logDebug(TAG, "Sent command #$executionId to Termux")

            if (pending == null) {
                return@withContext CommandResult(0, "Command sent to Termux", "", System.currentTimeMillis() - startTime)
            }

            val bundle = withTimeoutOrNull(timeout) { pending.await() }
                ?: return@withContext failure(
                    RESULT_TIMEOUT,
                    "Termux did not report a result within ${timeout.inWholeSeconds} seconds"
                )
            TermuxResultParser.parse(bundle, System.currentTimeMillis() - startTime)
        } catch (e: SecurityException) {
            ErrorHandler.logError(TAG, "Permission denied for Termux command", e)
            failure(RESULT_PERMISSION_DENIED, "Permission denied: ${e.message}")
        } catch (e: Exception) {
            ErrorHandler.logError(TAG, "Failed to execute Termux command", e)
            failure(RESULT_EXECUTION_ERROR, "Execution error: ${e.message}")
        } finally {
            TermuxResultReceiver.unregister(executionId)
        }
    }

    /** PendingIntent Termux sends its result bundle to; mutable because Termux fills in the extras. */
    private fun resultIntent(executionId: Int): PendingIntent {
        val intent = Intent(context, TermuxResultReceiver::class.java)
            .setAction(TermuxResultReceiver.ACTION_RESULT)
            .putExtra(TermuxResultReceiver.EXTRA_EXECUTION_ID, executionId)
        val mutable = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        return PendingIntent.getBroadcast(context, executionId, intent, PendingIntent.FLAG_ONE_SHOT or mutable)
    }

    /**
     * Run a script file in Termux
     *
     * @param scriptPath Path to the script (relative to Termux home or absolute)
     * @param args Arguments to pass to the script
     * @param interpreter Interpreter to use (e.g., "python", "node", "ruby")
     * @param timeout Maximum execution time
     */
    suspend fun runScript(
        scriptPath: String,
        args: List<String> = emptyList(),
        interpreter: String? = null,
        timeout: Duration = 60.seconds
    ): CommandResult {
        val command = buildString {
            if (interpreter != null) {
                append(shellQuote(interpreter)).append(" ")
            }
            append(shellPath(scriptPath))
            if (args.isNotEmpty()) {
                append(" ")
                append(args.joinToString(" ") { shellQuote(it) })
            }
        }

        return executeCommand(command, timeout = timeout)
    }

    /**
     * Install a package using pkg
     */
    suspend fun installPackage(packageName: String): CommandResult {
        return executeCommand("pkg install -y ${shellQuote(packageName)}", timeout = 120.seconds)
    }

    /**
     * Update package repository
     */
    suspend fun updatePackages(): CommandResult {
        return executeCommand("pkg update -y && pkg upgrade -y", timeout = 300.seconds)
    }

    /**
     * Check if a package is installed
     */
    suspend fun isPackageInstalled(packageName: String): Boolean {
        val result = executeCommand("pkg list-installed | grep -q -- ${shellQuote(packageName)}")
        return result.isSuccess
    }

    /**
     * Execute Git command. [command] is passed to git as written (e.g. "status --porcelain"), so it
     * must not contain untrusted text; [repoPath] is quoted.
     */
    suspend fun git(
        command: String,
        repoPath: String? = null,
        timeout: Duration = 60.seconds
    ): CommandResult {
        val fullCommand = if (repoPath != null) {
            "cd ${shellPath(repoPath)} && git $command"
        } else {
            "git $command"
        }
        return executeCommand(fullCommand, timeout = timeout)
    }

    /**
     * Clone a Git repository
     */
    suspend fun gitClone(
        repoUrl: String,
        targetDir: String? = null,
        branch: String? = null
    ): CommandResult {
        val command = buildString {
            append("git clone")
            if (branch != null) {
                append(" -b ").append(shellQuote(branch))
            }
            append(" ").append(shellQuote(repoUrl))
            if (targetDir != null) {
                append(" ").append(shellPath(targetDir))
            }
        }
        return executeCommand(command, timeout = 300.seconds)
    }

    /**
     * Execute SSH command on remote server
     */
    suspend fun ssh(
        host: String,
        command: String,
        user: String = "root",
        port: Int = 22,
        identityFile: String? = null,
        timeout: Duration = 30.seconds
    ): CommandResult {
        val sshCommand = buildString {
            append("ssh -o StrictHostKeyChecking=no -o ConnectTimeout=10")
            if (identityFile != null) {
                append(" -i ").append(shellPath(identityFile))
            }
            append(" -p $port ").append(shellQuote("$user@$host")).append(" ").append(shellQuote(command))
        }
        return executeCommand(sshCommand, timeout = timeout)
    }

    /**
     * Start a simple HTTP server
     */
    suspend fun startHttpServer(
        port: Int = 8080,
        directory: String = "."
    ): CommandResult {
        return executeCommand(
            "cd ${shellPath(directory)} && python -m http.server $port",
            background = true
        )
    }

    /**
     * Schedule a cron job
     *
     * @param schedule Cron schedule (e.g., "0 * * * *" for hourly)
     * @param command Command to execute
     * @return Result with the cron entry ID
     */
    suspend fun scheduleCronJob(
        schedule: String,
        command: String
    ): CommandResult {
        val cronEntry = "$schedule $command"

        // The entry reaches crontab verbatim (it is a crontab line, not a shell command here)
        val result = executeCommand(
            "(crontab -l 2>/dev/null; printf '%s\\n' ${shellQuote(cronEntry)}) | crontab -"
        )

        return if (result.isSuccess) {
            result.copy(stdout = "Cron job scheduled: $cronEntry")
        } else {
            result
        }
    }

    /**
     * List all cron jobs
     */
    suspend fun listCronJobs(): CommandResult {
        return executeCommand("crontab -l")
    }

    /**
     * Remove a cron job by pattern
     */
    suspend fun removeCronJob(pattern: String): CommandResult {
        return executeCommand(
            "crontab -l | grep -v -F -- ${shellQuote(pattern)} | crontab -"
        )
    }

    /**
     * Execute Python code directly
     */
    suspend fun python(
        code: String,
        args: List<String> = emptyList(),
        timeout: Duration = 30.seconds
    ): CommandResult {
        // Program and arguments each reach Python verbatim as single words (newlines included)
        val argv = args.joinToString("") { " " + shellQuote(it) }
        return executeCommand("python -c ${shellQuote(code)}$argv", timeout = timeout)
    }

    /**
     * Execute Node.js code directly
     */
    suspend fun node(
        code: String,
        timeout: Duration = 30.seconds
    ): CommandResult {
        return executeCommand("node -e ${shellQuote(code)}", timeout = timeout)
    }

    /**
     * Run [command] (bounded by [STREAM_TIMEOUT]) and emit its stdout line by line once Termux
     * reports the result. Termux's RUN_COMMAND interface returns output only when a command
     * finishes, so this is not a live stream; a failing command makes the flow throw
     * [IllegalStateException] with the error text.
     */
    fun observeCommandOutput(command: String): Flow<String> = flow {
        val result = executeCommand(command, timeout = STREAM_TIMEOUT)
        check(result.isSuccess) { result.stderr.ifBlank { "Command failed with exit code ${result.exitCode}" } }
        result.stdout.lineSequence().forEach { emit(it) }
    }.flowOn(Dispatchers.IO)

    /**
     * Get Termux home directory path
     */
    fun getTermuxHome(): String = "/data/data/com.termux/files/home"

    /**
     * Get Termux usr directory path
     */
    fun getTermuxUsr(): String = "/data/data/com.termux/files/usr"

    /**
     * Check if a command/binary exists in Termux
     */
    suspend fun commandExists(command: String): Boolean {
        val result = executeCommand("command -v ${shellQuote(command)}")
        return result.isSuccess && result.stdout.isNotBlank()
    }

    /**
     * Get environment variable from Termux
     */
    suspend fun getEnv(variable: String): String? {
        require(ENV_NAME.matches(variable)) { "Not an environment variable name: $variable" }
        val result = executeCommand("printenv $variable")
        return if (result.isSuccess && result.stdout.isNotBlank()) {
            result.stdout.trim()
        } else null
    }

    /**
     * Set environment variable in Termux (persists to .bashrc)
     */
    suspend fun setEnv(variable: String, value: String): CommandResult {
        require(ENV_NAME.matches(variable)) { "Not an environment variable name: $variable" }
        val line = "export $variable=${shellQuote(value)}"
        return executeCommand("printf '%s\\n' ${shellQuote(line)} >> ~/.bashrc")
    }

    private val ENV_NAME = Regex("[A-Za-z_][A-Za-z0-9_]*")
}

/**
 * Converts the result bundle Termux attaches to its PendingIntent (key
 * [TermuxResultParser.EXTRA_RESULT_BUNDLE]) into a [TermuxIntegrationService.CommandResult].
 *
 * Keys, as documented for Termux's RunCommandService: `stdout`, `stderr`, `exitCode`,
 * `stdout_original_length`, `stderr_original_length`, `err` (−1 = success, otherwise a Termux
 * error code) and `errmsg`.
 */
object TermuxResultParser {
    /** Intent extra holding the result bundle. */
    const val EXTRA_RESULT_BUNDLE = "result"
    private const val ERR_SUCCESS = -1 // Activity.RESULT_OK

    /** Steps the user takes when Termux refuses commands from other apps. */
    const val ALLOW_EXTERNAL_APPS_HINT =
        "Termux refuses commands from other apps. Open Termux and run: " +
            "mkdir -p ~/.termux && echo 'allow-external-apps=true' >> ~/.termux/termux.properties && termux-reload-settings"

    /** Parse [bundle]; [elapsedMs] becomes [TermuxIntegrationService.CommandResult.executionTimeMs]. */
    fun parse(bundle: Bundle?, elapsedMs: Long = 0): TermuxIntegrationService.CommandResult {
        if (bundle == null) {
            return TermuxIntegrationService.CommandResult(
                TermuxIntegrationService.RESULT_EXECUTION_ERROR, "", "Termux returned no result", elapsedMs
            )
        }
        val stdout = bundle.getString("stdout").orEmpty()
        val stderr = bundle.getString("stderr").orEmpty()
        val err = bundle.getInt("err", ERR_SUCCESS)
        val errmsg = bundle.getString("errmsg").orEmpty()
        val truncated = originalLength(bundle, "stdout_original_length") > stdout.length ||
            originalLength(bundle, "stderr_original_length") > stderr.length

        if (err != ERR_SUCCESS) {
            val externalAppsDisabled = errmsg.contains("allow-external-apps", ignoreCase = true)
            return TermuxIntegrationService.CommandResult(
                exitCode = if (externalAppsDisabled) TermuxIntegrationService.RESULT_EXTERNAL_APPS_DISABLED
                    else TermuxIntegrationService.RESULT_EXECUTION_ERROR,
                stdout = stdout.trim(),
                stderr = buildString {
                    append(if (externalAppsDisabled) ALLOW_EXTERNAL_APPS_HINT else "Termux error $err: ${errmsg.ifBlank { "no message" }}")
                    if (stderr.isNotBlank()) append("\n").append(stderr.trim())
                },
                executionTimeMs = elapsedMs,
                truncated = truncated
            )
        }
        if (!bundle.containsKey("exitCode")) {
            return TermuxIntegrationService.CommandResult(
                TermuxIntegrationService.RESULT_EXECUTION_ERROR, stdout.trim(),
                "Termux reported no exit code", elapsedMs, truncated
            )
        }
        return TermuxIntegrationService.CommandResult(
            exitCode = bundle.getInt("exitCode"),
            stdout = stdout.trim(),
            stderr = stderr.trim(),
            executionTimeMs = elapsedMs,
            truncated = truncated
        )
    }

    private fun originalLength(bundle: Bundle, key: String): Int =
        bundle.getString(key)?.toIntOrNull() ?: bundle.getInt(key, -1)
}

/**
 * Receives Termux's command results (sent through the PendingIntent passed with each
 * RUN_COMMAND) and hands them to the waiting [TermuxIntegrationService.executeCommand] call.
 * Declared in the manifest, not exported: only PendingIntents created by this app reach it.
 */
class TermuxResultReceiver : BroadcastReceiver() {

    companion object {
        /** Action of the result intents. */
        const val ACTION_RESULT = "org.ninelym.togai.TERMUX_RESULT"
        /** Extra identifying which command a result belongs to. */
        const val EXTRA_EXECUTION_ID = "org.ninelym.togai.TERMUX_EXECUTION_ID"

        private val waiting = ConcurrentHashMap<Int, CompletableDeferred<Bundle?>>()

        internal fun register(executionId: Int): CompletableDeferred<Bundle?> =
            CompletableDeferred<Bundle?>().also { waiting[executionId] = it }

        internal fun unregister(executionId: Int) {
            waiting.remove(executionId)
        }
    }

    /** Completes the call waiting for this result; results nobody waits for are dropped. */
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getIntExtra(EXTRA_EXECUTION_ID, -1)
        waiting.remove(id)?.complete(intent.getBundleExtra(TermuxResultParser.EXTRA_RESULT_BUNDLE))
    }
}
