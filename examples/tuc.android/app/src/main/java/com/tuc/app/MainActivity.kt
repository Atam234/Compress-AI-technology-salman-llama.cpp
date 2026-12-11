package com.tuc.app

import android.app.ActivityManager
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.arm.aichat.AiChat
import com.arm.aichat.InferenceEngine
import com.arm.aichat.gguf.GgufMetadata
import com.arm.aichat.gguf.GgufMetadataReader
import com.google.android.material.floatingactionbutton.FloatingActionButton
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.UUID

class MainActivity : AppCompatActivity() {

    private lateinit var ggufTv: TextView
    private lateinit var messagesRv: RecyclerView
    private lateinit var userInputEt: EditText
    private lateinit var userActionFab: FloatingActionButton

    private lateinit var engine: InferenceEngine
    private val engineReady = CompletableDeferred<InferenceEngine>()
    private var generationJob: Job? = null

    private var isModelReady = false
    private val messages = mutableListOf<Message>()
    private val lastAssistantMsg = StringBuilder()
    private val messageAdapter = MessageAdapter(messages)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContentView(R.layout.activity_main)

        val root = findViewById<android.view.View>(R.id.main)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.updatePadding(top = bars.top, bottom = bars.bottom, left = bars.left, right = bars.right)
            WindowInsetsCompat.CONSUMED
        }

        ggufTv = findViewById(R.id.gguf)
        messagesRv = findViewById(R.id.messages)
        messagesRv.layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }
        messagesRv.adapter = messageAdapter
        userInputEt = findViewById(R.id.user_input)
        userActionFab = findViewById(R.id.fab)

        showLastFailure()

        lifecycleScope.launch(Dispatchers.Default) {
            try {
                engine = AiChat.getInferenceEngine(applicationContext)
                engineReady.complete(engine)
            } catch (e: Throwable) {
                Log.e(TAG, "Engine init failed", e)
                engineReady.completeExceptionally(e)
                withContext(Dispatchers.Main) { showError(getString(R.string.err_engine), e) }
            }
        }

        userActionFab.setOnClickListener {
            if (isModelReady) {
                handleUserInput()
            } else {
                getContent.launch(arrayOf("*/*"))
            }
        }
    }

    private val getContent = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        Log.i(TAG, "Selected file uri: $uri")
        uri?.let { handleSelectedModel(it) }
    }

    private fun handleSelectedModel(uri: Uri) {
        userActionFab.isEnabled = false
        userInputEt.setHint(R.string.hint_parsing)

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val metadata = contentResolver.openInputStream(uri)?.use {
                    GgufMetadataReader.create().readStructuredMetadata(it)
                } ?: error(getString(R.string.err_open))
                Log.i(TAG, "GGUF parsed: \n$metadata")
                val modelName = metadata.filename() + FILE_EXTENSION_GGUF
                withContext(Dispatchers.Main) {
                    ggufTv.text = modelName
                }

                val modelFile = contentResolver.openInputStream(uri)?.use { input ->
                    ensureModelFile(modelName, input)
                } ?: error(getString(R.string.err_open))

                val availMem = availableMemory()
                if (modelFile.length() > availMem) {
                    withContext(Dispatchers.Main) {
                        ggufTv.text = getString(R.string.warn_memory, modelName, mb(modelFile.length()), mb(availMem))
                    }
                }

                loadModel(modelName, modelFile)

                withContext(Dispatchers.Main) {
                    ggufTv.text = modelName
                    isModelReady = true
                    userInputEt.setHint(R.string.hint_type)
                    userInputEt.isEnabled = true
                    userActionFab.setImageResource(R.drawable.outline_send_24)
                    userActionFab.isEnabled = true
                }
            } catch (e: Throwable) {
                Log.e(TAG, "Failed to load model", e)
                withContext(Dispatchers.Main) {
                    showError(getString(R.string.err_load), e)
                    userInputEt.setHint(R.string.hint_pick_model)
                    userActionFab.isEnabled = true
                }
            }
        }
    }

    private suspend fun ensureModelFile(modelName: String, input: InputStream) =
        withContext(Dispatchers.IO) {
            val file = File(ensureModelsDirectory(), modelName)
            if (!file.exists()) {
                withContext(Dispatchers.Main) {
                    userInputEt.setHint(R.string.hint_copying)
                }
                // copy to temp file first, so a broken copy is never used as a model
                val tmp = File(file.path + ".tmp")
                try {
                    FileOutputStream(tmp).use { input.copyTo(it) }
                    check(tmp.renameTo(file)) { "Cannot rename ${tmp.name}" }
                } finally {
                    tmp.delete()
                }
            }
            file
        }

    private suspend fun loadModel(modelName: String, modelFile: File) {
        Log.i(TAG, "Loading model $modelName")
        withContext(Dispatchers.Main) {
            userInputEt.setHint(R.string.hint_loading)
        }
        engineReady.await()
        val state = withTimeout(ENGINE_INIT_TIMEOUT_MS) {
            engine.state.first { it is InferenceEngine.State.Initialized || it is InferenceEngine.State.Error }
        }
        if (state is InferenceEngine.State.Error) {
            // reset error left by a previous failed load
            engine.cleanUp()
        }

        // marker stays on disk if the process dies during load (for example out of memory)
        val marker = loadingMarker()
        marker.writeText(modelName)
        try {
            engine.loadModel(modelFile.path)
        } catch (e: Throwable) {
            // a model that fails to load is likely broken or unsupported, remove it so it can be picked again
            modelFile.delete()
            throw e
        } finally {
            marker.delete()
        }
    }

    private fun availableMemory(): Long {
        val info = ActivityManager.MemoryInfo()
        getSystemService(ActivityManager::class.java).getMemoryInfo(info)
        return info.availMem
    }

    private fun mb(bytes: Long) = bytes / (1024 * 1024)

    private fun loadingMarker() = File(filesDir, LOADING_MARKER)

    private fun showError(title: String, e: Throwable) {
        ggufTv.maxLines = Int.MAX_VALUE
        ggufTv.text = "$title\n\n${e.javaClass.simpleName}: ${e.message ?: ""}"
    }

    private fun showLastFailure() {
        val crash = (application as TucApp).crashFile()
        val marker = loadingMarker()
        when {
            crash.exists() -> {
                ggufTv.maxLines = 12
                ggufTv.text = getString(R.string.err_last_crash) + "\n\n" + crash.readText().take(1500)
                crash.delete()
            }
            marker.exists() -> {
                val name = marker.readText()
                ggufTv.text = getString(R.string.err_last_load, name)
                File(ensureModelsDirectory(), name).delete()
                marker.delete()
            }
        }
    }

    private fun handleUserInput() {
        val userMsg = userInputEt.text.toString().trim()
        if (userMsg.isEmpty()) {
            Toast.makeText(this, R.string.toast_empty, Toast.LENGTH_SHORT).show()
            return
        }

        userInputEt.text = null
        userInputEt.isEnabled = false
        userActionFab.isEnabled = false

        messages.add(Message(UUID.randomUUID().toString(), userMsg, true))
        lastAssistantMsg.clear()
        messages.add(Message(UUID.randomUUID().toString(), "", false))
        messageAdapter.notifyItemRangeInserted(messages.size - 2, 2)
        messagesRv.scrollToPosition(messages.size - 1)

        generationJob = lifecycleScope.launch(Dispatchers.Default) {
            engine.sendUserPrompt(userMsg)
                .catch { e ->
                    Log.e(TAG, "Generation failed", e)
                    withContext(Dispatchers.Main) { showError(getString(R.string.err_generate), e) }
                }
                .onCompletion {
                    withContext(Dispatchers.Main) {
                        userInputEt.isEnabled = true
                        userActionFab.isEnabled = true
                    }
                }.collect { token ->
                    withContext(Dispatchers.Main) {
                        val last = messages.size - 1
                        check(last >= 0 && !messages[last].isUser)
                        messages[last] = messages[last].copy(content = lastAssistantMsg.append(token).toString())
                        messageAdapter.notifyItemChanged(last)
                        messagesRv.scrollToPosition(last)
                    }
                }
        }
    }

    private fun ensureModelsDirectory() =
        File(filesDir, DIRECTORY_MODELS).also {
            if (it.exists() && !it.isDirectory) { it.delete() }
            if (!it.exists()) { it.mkdir() }
        }

    override fun onStop() {
        generationJob?.cancel()
        super.onStop()
    }

    override fun onDestroy() {
        if (::engine.isInitialized) {
            engine.destroy()
        }
        super.onDestroy()
    }

    companion object {
        private val TAG = MainActivity::class.java.simpleName

        private const val DIRECTORY_MODELS = "models"
        private const val FILE_EXTENSION_GGUF = ".gguf"
        private const val LOADING_MARKER = "loading_model.txt"
        private const val ENGINE_INIT_TIMEOUT_MS = 30_000L
    }
}

fun GgufMetadata.filename() = when {
    basic.name != null -> {
        basic.name?.let { name ->
            basic.sizeLabel?.let { size ->
                "$name-$size"
            } ?: name
        }
    }
    architecture?.architecture != null -> {
        architecture?.architecture?.let { arch ->
            basic.uuid?.let { uuid ->
                "$arch-$uuid"
            } ?: "$arch-${System.currentTimeMillis()}"
        }
    }
    else -> {
        "model-${System.currentTimeMillis().toHexString()}"
    }
}
