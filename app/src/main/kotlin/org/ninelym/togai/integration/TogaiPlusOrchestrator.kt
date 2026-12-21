package org.ninelym.togai.integration

import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.Serializable
import org.ninelym.llm.LanguageModels
import org.ninelym.togai.util.ErrorHandler
import java.io.File
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Decides whether a shell command proposed by the model may run. The UI implements it by showing
 * the command to the user and returning their answer; returning false cancels the command.
 */
fun interface CommandConfirmation {
    /** Ask the user whether [command] (proposed for their [request]) may run. */
    suspend fun confirm(command: String, request: String): Boolean
}

/**
 * Togai+ Unified Automation Engine
 *
 * Orchestrates the Togai+ integrations for multi-step workflows:
 * - Termux (Linux commands, scripts, SSH, Git)
 * - The configured language model ([org.ninelym.llm.LanguageModels]) for text steps, and its
 *   media endpoint for speech steps
 * - Total Commander / local file operations ([totalCommander])
 */
class TogaiPlusOrchestrator internal constructor(
    private val context: Context,
    private val model: ModelProvider = LanguageModels::current,
    termuxService: TermuxIntegrationService? = null
) {

    companion object {
        private const val TAG = "TogaiPlusOrchestrator"

        /** Commands refused even when the user confirms them (defence in depth). */
        internal val BLOCKED_COMMAND_PATTERNS = listOf(
            Regex("""rm\s+(-[a-zA-Z]*\s+)*(/|~|\${'$'}HOME)(\s|$|/\*)"""),
            Regex("""\bmkfs\b"""),
            Regex(""":\(\)\s*\{\s*:\|:&\s*\};:"""),
            Regex("""\bdd\s+.*of=/dev/"""),
            Regex(""">\s*/dev/(sd|block|mmcblk)"""),
            Regex("""\bchmod\s+-R\s+[0-7]{3,4}\s+/(\s|$)""")
        )

        @Volatile
        private var instance: TogaiPlusOrchestrator? = null

        /** The app-wide instance (bound to the application context). */
        fun getInstance(context: Context): TogaiPlusOrchestrator {
            return instance ?: synchronized(this) {
                instance ?: TogaiPlusOrchestrator(context.applicationContext).also {
                    instance = it
                }
            }
        }
    }

    /** Termux command execution. */
    val termux: TermuxIntegrationService by lazy {
        termuxService ?: TermuxIntegrationService.getInstance(context)
    }

    /** Local and Total Commander file operations. */
    val totalCommander: TotalCommanderService by lazy {
        TotalCommanderService.getInstance(context)
    }

    // Orchestrator state
    private val _state = MutableStateFlow(OrchestratorState())

    /** Availability of the integrations and number of running workflows. */
    val state: StateFlow<OrchestratorState> = _state.asStateFlow()

    /** Availability of the integrations and number of running workflows. */
    data class OrchestratorState(
        val isInitialized: Boolean = false,
        val termuxAvailable: Boolean = false,
        val modelConfigured: Boolean = false,
        val activeWorkflows: Int = 0,
        val lastError: String? = null
    )

    // ========== Initialization ==========

    /**
     * Check which integrations are usable: Termux (installed and permitted) and the configured
     * language model. Fails when Termux is not installed.
     */
    suspend fun initialize(onProgress: (String) -> Unit = {}): InitResult {
        try {
            onProgress("Checking Termux...")
            val termuxStatus = termux.checkTermuxStatus()

            if (!termuxStatus.isTermuxInstalled) {
                return InitResult.Error("Termux is not installed. Please install from F-Droid.")
            }

            onProgress("Checking the language model...")
            val modelConfigured = model().isSuccess
            _state.update {
                it.copy(
                    isInitialized = true,
                    termuxAvailable = termuxStatus.isFullyAvailable,
                    modelConfigured = modelConfigured
                )
            }
            onProgress("Togai+ ready!")

            return InitResult.Success(
                termuxVersion = termuxStatus.termuxVersion,
                termuxPermitted = termuxStatus.hasRunCommandPermission,
                modelConfigured = modelConfigured
            )
        } catch (e: Exception) {
            ErrorHandler.logError(TAG, "Initialization failed", e)
            _state.update { it.copy(lastError = e.message) }
            return InitResult.Error(e.message ?: "Unknown error")
        }
    }

    /** Outcome of [initialize]. */
    sealed class InitResult {
        /** Termux is installed; the flags say whether commands and model steps can run. */
        data class Success(
            val termuxVersion: String?,
            val termuxPermitted: Boolean,
            val modelConfigured: Boolean
        ) : InitResult()

        /** Togai+ cannot run; [message] says why. */
        data class Error(val message: String) : InitResult()
    }

    // ========== Workflow Engine ==========

    /**
     * Available integration services
     */
    enum class Service {
        TERMUX,
        LLM,
        SPEECH,
        FILE
    }

    /**
     * Workflow step definition
     */
    @Serializable
    data class WorkflowStep(
        val id: String,
        val service: String,
        val action: String,
        val params: Map<String, String> = emptyMap(),
        val dependsOn: List<String> = emptyList(),
        val continueOnError: Boolean = false
    )

    /**
     * Workflow execution result
     */
    data class WorkflowResult(
        val success: Boolean,
        val stepResults: Map<String, StepResult>,
        val totalTimeMs: Long,
        val errors: List<String>
    )

    data class StepResult(
        val stepId: String,
        val success: Boolean,
        val output: String,
        val timeMs: Long
    )

    /**
     * Execute a workflow
     */
    suspend fun executeWorkflow(
        steps: List<WorkflowStep>,
        onStepComplete: (StepResult) -> Unit = {}
    ): WorkflowResult {
        val startTime = System.currentTimeMillis()
        val results = mutableMapOf<String, StepResult>()
        val errors = mutableListOf<String>()

        _state.update { it.copy(activeWorkflows = it.activeWorkflows + 1) }

        try {
            for (step in steps) {
                // Check dependencies
                val dependenciesMet = step.dependsOn.all { depId ->
                    results[depId]?.success == true
                }

                if (!dependenciesMet && !step.continueOnError) {
                    errors.add("Step '${step.id}' skipped: dependencies not met")
                    continue
                }

                // Execute step
                val stepStart = System.currentTimeMillis()
                val result = executeStep(step, results)
                val stepTime = System.currentTimeMillis() - stepStart

                val stepResult = StepResult(
                    stepId = step.id,
                    success = result.first,
                    output = result.second,
                    timeMs = stepTime
                )

                results[step.id] = stepResult
                onStepComplete(stepResult)

                if (!result.first) {
                    errors.add("Step '${step.id}' failed: ${result.second}")
                    if (!step.continueOnError) {
                        break
                    }
                }
            }

        } finally {
            _state.update { it.copy(activeWorkflows = it.activeWorkflows - 1) }
        }

        return WorkflowResult(
            success = errors.isEmpty(),
            stepResults = results,
            totalTimeMs = System.currentTimeMillis() - startTime,
            errors = errors
        )
    }

    /**
     * Execute a single workflow step
     */
    private suspend fun executeStep(
        step: WorkflowStep,
        previousResults: Map<String, StepResult>
    ): Pair<Boolean, String> {
        // Interpolate variables from previous results
        val params = step.params.mapValues { (_, value) ->
            interpolateVariables(value, previousResults)
        }

        return when (step.service.uppercase()) {
            "TERMUX" -> executeTermuxStep(step.action, params)
            "LLM" -> executeLLMStep(step.action, params)
            "SPEECH" -> executeSpeechStep(step.action, params)
            "FILE" -> executeFileStep(step.action, params)
            else -> false to "Unknown service: ${step.service}"
        }
    }

    /**
     * Interpolate {{stepId.output}} variables
     */
    private fun interpolateVariables(
        template: String,
        results: Map<String, StepResult>
    ): String {
        var result = template
        val pattern = """\{\{(\w+)\.output\}\}""".toRegex()

        pattern.findAll(template).forEach { match ->
            val stepId = match.groupValues[1]
            val replacement = results[stepId]?.output ?: ""
            result = result.replace(match.value, replacement)
        }

        return result
    }

    private suspend fun executeTermuxStep(
        action: String,
        params: Map<String, String>
    ): Pair<Boolean, String> {
        return when (action.lowercase()) {
            "command", "exec" -> {
                val command = params["command"] ?: return false to "Missing 'command' parameter"
                val result = termux.executeCommand(command)
                result.isSuccess to (if (result.isSuccess) result.stdout else result.stderr)
            }
            "git_clone" -> {
                val url = params["url"] ?: return false to "Missing 'url' parameter"
                val dir = params["directory"]
                val result = termux.gitClone(url, dir)
                result.isSuccess to result.stdout
            }
            "git_status" -> {
                val path = params["path"] ?: "."
                val status = termux.getGitStatus(path)
                true to status.toString()
            }
            "python" -> {
                val code = params["code"] ?: return false to "Missing 'code' parameter"
                val result = termux.python(code)
                result.isSuccess to result.stdout
            }
            "install_package" -> {
                val pkg = params["package"] ?: return false to "Missing 'package' parameter"
                val result = termux.installPackage(pkg)
                result.isSuccess to result.stdout
            }
            else -> false to "Unknown Termux action: $action"
        }
    }

    private suspend fun executeLLMStep(
        action: String,
        params: Map<String, String>
    ): Pair<Boolean, String> = try {
        runLLMStep(action, params)
    } catch (e: IntegrationModelException) {
        false to (e.message ?: "Model request failed")
    }

    private suspend fun runLLMStep(
        action: String,
        params: Map<String, String>
    ): Pair<Boolean, String> {
        return when (action.lowercase()) {
            "chat", "ask" -> {
                val prompt = params["prompt"] ?: return false to "Missing 'prompt' parameter"
                true to askModel(prompt, params["system"], model)
            }
            "summarize" -> {
                val text = params["text"] ?: return false to "Missing 'text' parameter"
                true to askModel(
                    prompt = "Summarize the following text concisely:\n\n$text",
                    systemPrompt = "You are a helpful assistant that summarizes text clearly and concisely.",
                    provider = model
                )
            }
            "analyze" -> {
                val text = params["text"] ?: return false to "Missing 'text' parameter"
                true to askModel(
                    prompt = "Analyze the following and provide insights:\n\n$text",
                    systemPrompt = "You are an expert analyst. Provide clear, actionable insights.",
                    provider = model
                )
            }
            else -> false to "Unknown LLM action: $action"
        }
    }

    /**
     * Speech steps use the configured media endpoint ([LanguageModels.currentMediaEndpoint]):
     * `transcribe` (audio_path) returns the text, `synthesize` (text, [voice]) writes a WAV file
     * to the cache directory and returns its path.
     */
    private suspend fun executeSpeechStep(
        action: String,
        params: Map<String, String>
    ): Pair<Boolean, String> {
        val endpoint = LanguageModels.currentMediaEndpoint().getOrElse {
            return false to "No speech model endpoint: ${it.message}"
        }
        return when (action.lowercase()) {
            "transcribe" -> {
                val audioPath = params["audio_path"] ?: return false to "Missing 'audio_path' parameter"
                val audio = File(audioPath)
                if (!audio.isFile) return false to "No audio file at $audioPath"
                endpoint.transcribe(audio).fold(
                    onSuccess = { text -> text.isNotBlank() to text.ifBlank { "Transcription returned no text" } },
                    onFailure = { false to (it.message ?: "Transcription failed") }
                )
            }
            "synthesize", "speak" -> {
                val text = params["text"] ?: return false to "Missing 'text' parameter"
                val voice = params["voice"] ?: "alloy"
                endpoint.speech(text, voice).fold(
                    onSuccess = { audio ->
                        val out = File(File(context.cacheDir, "togai_speech").apply { mkdirs() }, "speech_${System.currentTimeMillis()}.wav")
                        out.writeBytes(audio)
                        true to out.absolutePath
                    },
                    onFailure = { false to (it.message ?: "Speech synthesis failed") }
                )
            }
            else -> false to "Unknown Speech action: $action"
        }
    }

    private suspend fun executeFileStep(
        action: String,
        params: Map<String, String>
    ): Pair<Boolean, String> {
        return when (action.lowercase()) {
            "read" -> {
                val path = params["path"] ?: return false to "Missing 'path' parameter"
                val result = termux.executeCommand("cat ${shellPath(path)}")
                result.isSuccess to (if (result.isSuccess) result.stdout else result.stderr)
            }
            "write" -> {
                val path = params["path"] ?: return false to "Missing 'path' parameter"
                val content = params["content"] ?: return false to "Missing 'content' parameter"
                val result = termux.executeCommand("printf '%s' ${shellQuote(content)} > ${shellPath(path)}")
                result.isSuccess to (if (result.isSuccess) "File written to $path" else result.stderr)
            }
            "list" -> {
                val path = params["path"] ?: "."
                val result = termux.executeCommand("ls -la ${shellPath(path)}")
                result.isSuccess to (if (result.isSuccess) result.stdout else result.stderr)
            }
            "find" -> {
                val pattern = params["pattern"] ?: "*"
                val path = params["path"] ?: "."
                val files = termux.findFiles(path, pattern)
                true to files.joinToString("\n")
            }
            else -> false to "Unknown File action: $action"
        }
    }

    // ========== Predefined Workflows ==========

    /**
     * Clone a repo and summarize its TODOs
     */
    suspend fun analyzeRepoTodos(
        repoUrl: String,
        targetDir: String = "~/repo_analysis"
    ): WorkflowResult {
        val steps = listOf(
            WorkflowStep(
                id = "clone",
                service = "TERMUX",
                action = "git_clone",
                params = mapOf("url" to repoUrl, "directory" to targetDir)
            ),
            WorkflowStep(
                id = "find_todos",
                service = "TERMUX",
                action = "command",
                params = mapOf("command" to "grep -rn 'TODO\\|FIXME' ${shellPath(targetDir)} --include='*.kt' --include='*.java' --include='*.py' --include='*.js' 2>/dev/null | head -50"),
                dependsOn = listOf("clone")
            ),
            WorkflowStep(
                id = "summarize",
                service = "LLM",
                action = "summarize",
                params = mapOf("text" to "{{find_todos.output}}"),
                dependsOn = listOf("find_todos")
            )
        )

        return executeWorkflow(steps)
    }

    /**
     * Setup a Python project with AI assistance
     */
    suspend fun setupPythonProject(
        projectName: String,
        description: String,
        packages: List<String> = emptyList()
    ): WorkflowResult {
        val dir = shellPath("~/$projectName")
        val steps = mutableListOf(
            WorkflowStep(
                id = "create_dir",
                service = "TERMUX",
                action = "command",
                params = mapOf("command" to "mkdir -p $dir")
            ),
            WorkflowStep(
                id = "create_venv",
                service = "TERMUX",
                action = "command",
                params = mapOf("command" to "cd $dir && python -m venv venv"),
                dependsOn = listOf("create_dir")
            ),
            WorkflowStep(
                id = "generate_readme",
                service = "LLM",
                action = "ask",
                params = mapOf(
                    "prompt" to "Generate a README.md for a Python project called '$projectName'. Description: $description. Include sections for Installation, Usage, and Contributing. Use markdown format.",
                    "system" to "You are a technical writer. Output only the README content, no explanations."
                )
            ),
            WorkflowStep(
                id = "write_readme",
                service = "FILE",
                action = "write",
                params = mapOf(
                    "path" to "~/$projectName/README.md",
                    "content" to "{{generate_readme.output}}"
                ),
                dependsOn = listOf("generate_readme", "create_dir")
            )
        )

        if (packages.isNotEmpty()) {
            steps.add(
                WorkflowStep(
                    id = "install_packages",
                    service = "TERMUX",
                    action = "command",
                    params = mapOf("command" to "cd $dir && . venv/bin/activate && pip install ${packages.joinToString(" ") { shellQuote(it) }}"),
                    dependsOn = listOf("create_venv")
                )
            )
        }

        return executeWorkflow(steps)
    }

    /**
     * Monitor server and alert on issues
     */
    suspend fun monitorServer(
        host: String,
        checkIntervalSeconds: Int = 60,
        onAlert: (String) -> Unit
    ) = coroutineScope {
        launch {
            while (isActive) {
                val pingResult = termux.pingHost(host, count = 2)

                if (!pingResult.isReachable) {
                    val analysis = runCatching {
                        askModel(
                            prompt = "Server $host is not responding. Ping output: ${pingResult.rawOutput}. What might be wrong and what should I check?",
                            systemPrompt = "You are a DevOps expert. Provide brief, actionable troubleshooting steps.",
                            provider = model
                        )
                    }.getOrElse { "(no analysis: ${it.message})" }
                    onAlert("🚨 Server $host is DOWN!\n\nAI Analysis:\n$analysis")
                }

                delay(checkIntervalSeconds * 1000L)
            }
        }
    }

    /**
     * Process files with AI
     */
    suspend fun processFilesWithAI(
        directory: String,
        pattern: String,
        prompt: String
    ): Map<String, String> {
        val results = mutableMapOf<String, String>()
        val files = termux.findFiles(directory, pattern)

        for (file in files.take(10)) { // Limit to 10 files
            val contentResult = termux.executeCommand("cat ${shellQuote(file)}")
            if (contentResult.isSuccess) {
                val analysis = askModel(
                    prompt = "$prompt\n\nFile: $file\n\nContent:\n${contentResult.stdout.take(2000)}",
                    systemPrompt = "You are a code analyst. Be concise.",
                    provider = model
                )
                results[file] = analysis
            }
        }

        return results
    }

    // ========== Quick Actions ==========

    /**
     * Ask AI a question with system context
     */
    suspend fun ask(prompt: String): String {
        // Get some context
        val contextResult = termux.executeCommand("pwd && date && uname -a")
        val context = if (contextResult.isSuccess) contextResult.stdout else ""

        return askModel(
            provider = model,
            prompt = prompt,
            systemPrompt = """You are Togai+, an AI assistant integrated with a Linux environment via Termux.
                |Current context:
                |$context
                |
                |You can help with coding, system administration, file management, and more.
                |Be concise and practical.""".trimMargin()
        )
    }

    /**
     * Turn a natural-language request into one shell command with the model and run it in
     * Termux — only after [confirmation] approves the exact command. Commands matching
     * [BLOCKED_COMMAND_PATTERNS] are refused even when approved.
     */
    suspend fun execute(naturalLanguageCommand: String, confirmation: CommandConfirmation): String {
        val shellCommand = askModel(
            prompt = "Convert this request to a single shell command (output ONLY the command, nothing else): $naturalLanguageCommand",
            systemPrompt = "You are a shell expert. Output only the command, no explanations or markdown.",
            provider = model
        ).trim().removePrefix("```bash").removePrefix("```sh").removePrefix("```").removeSuffix("```").trim()

        if (shellCommand.isBlank()) return "The model proposed no command."
        if (BLOCKED_COMMAND_PATTERNS.any { it.containsMatchIn(shellCommand) }) {
            return "Refusing to execute potentially dangerous command: $shellCommand"
        }
        if (!confirmation.confirm(shellCommand, naturalLanguageCommand)) {
            return "Cancelled: you did not approve the command: $shellCommand"
        }

        val result = termux.executeCommand(shellCommand)

        return buildString {
            appendLine("Command: $shellCommand")
            appendLine("Exit code: ${result.exitCode}")
            if (result.stdout.isNotBlank()) {
                appendLine("Output:\n${result.stdout}")
            }
            if (result.stderr.isNotBlank()) {
                appendLine("Errors:\n${result.stderr}")
            }
        }
    }
}
