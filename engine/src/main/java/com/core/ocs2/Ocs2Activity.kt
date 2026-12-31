package com.core.ocs2

import android.app.Dialog
import android.app.NativeActivity
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.os.Process
import android.text.InputType
import android.util.AtomicFile
import android.util.Log
import android.view.SurfaceHolder
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Toast
import androidx.annotation.Keep
import com.core.diagnostics.DiagnosticContext
import com.core.diagnostics.DiagnosticTermination
import com.core.diagnostics.Diagnostics
import com.core.engine.EngineHostDiagnostic
import com.core.engine.EnginePlayerOrientation
import com.core.engine.EngineSurfaceStartupController
import com.core.engine.EngineUiText
import com.core.engine.LaunchContract
import com.core.engine.R
import com.core.nativeplugin.Ocs2KernelStore
import com.core.nativeplugin.NativeRuntimePack
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.tvp.kirikiri2.KrDialogStyle

/**
 * OCS2 (CatSystem2) NativeActivity host.
 *
 * The App process writes `filesDir/ocs2/launch.cfg` and starts this Activity with the matching
 * token extra. Before [super.onCreate] this host validates the token/config handshake and the
 * paired runtime libraries (`libcs2_player_android.so` and `libc++_shared.so`) from the same
 * runtime-pack directory. The thin `cs2_loader` re-checks the same state through JNI before
 * dlopen() of the engine library.
 *
 * D5 (confirmed design): Back stays an in-game input. ocs2 maps Back to right-click (closes the
 * backlog/settings or restores the text window). The app manifest sets
 * `enableOnBackInvokedCallback="false"`, so Android delivers Back as a native key event to this
 * NativeActivity. Do NOT add DoubleBackExit or override dispatchKeyEvent/onBackPressed here;
 * this intentionally differs from TyranorNext's unified host back/exit protocol.
 */
class Ocs2Activity : NativeActivity() {
    override fun setRequestedOrientation(requestedOrientation: Int) {
        EnginePlayerOrientation.applyWithSuper(this) { super.setRequestedOrientation(it) }
    }

    @Volatile private var startupAllowed = false
    @Volatile private var loaderFailed = false
    @Volatile private var destroyed = false
    private var nativeStartupFailed = false
    private var normalExit = false
    private var terminationRecorded = false
    private var diagnosticContext = DiagnosticContext()
    private var startupController: EngineSurfaceStartupController? = null
    @Volatile private var startupSurfaceHolder: SurfaceHolder? = null
    @Volatile private var cachedLibraryPair: Pair<String, String>? = null
    private var audioManager: AudioManager? = null
    private var focusRequest: AudioFocusRequest? = null
    private val audioFocusListener = AudioManager.OnAudioFocusChangeListener { }
    private var promptDialog: Dialog? = null
    private var messageDialog: Dialog? = null
    private val messageLock = Any()
    @Volatile private var pendingMessage: MessageRequest? = null

    @Keep
    fun shouldStartOcs2Native(): Boolean = startupAllowed

    @Keep
    fun resolveOcs2EngineLibraryPath(): String? = cachedLibraryPair?.first

    @Keep
    fun resolveOcs2CxxLibraryPath(): String? = cachedLibraryPair?.second

    private fun validateLibraryPair(enginePath: String?, cxxPath: String?): Pair<String, String>? {
        if (enginePath.isNullOrEmpty() || cxxPath.isNullOrEmpty()) return null
        val engineFile = File(enginePath)
        val cxxFile = File(cxxPath)
        if (engineFile.name != ENGINE_LIBRARY_NAME || cxxFile.name != CXX_LIBRARY_NAME) return null
        val engineCanonical = runCatching { engineFile.canonicalFile }.getOrNull() ?: return null
        val cxxCanonical = runCatching { cxxFile.canonicalFile }.getOrNull() ?: return null
        if (engineCanonical.name != ENGINE_LIBRARY_NAME || cxxCanonical.name != CXX_LIBRARY_NAME) return null
        val parent = engineCanonical.parentFile ?: return null
        if (parent != cxxCanonical.parentFile) return null
        val allowed = listOf(OCS2_RUNTIME_DIR, "${OCS2_RUNTIME_DIR}_downloaded").any { directory ->
            val root = runCatching {
                File(File(filesDir, "engine_runtime"), directory).canonicalFile
            }.getOrNull()
            root != null && (parent == root ||
                parent.path.startsWith(root.path + File.separator))
        }
        if (!allowed) return null
        return engineCanonical.path to cxxCanonical.path
    }

    /** Called from ANativeActivity_onCreate, including rejected launch handshakes. */
    @Keep
    fun recordOcs2LoaderFailure(stage: Int): Boolean {
        val diagnostic = when (stage) {
            1 -> EngineHostDiagnostic.ENGINE_OCS2_HANDSHAKE_FAILED
            2 -> EngineHostDiagnostic.ENGINE_OCS2_LIBRARY_LOAD_FAILED
            3 -> EngineHostDiagnostic.ENGINE_OCS2_ENTRYPOINT_MISSING
            else -> return false
        }
        loaderFailed = true
        diagnostic.record(diagnosticContext)
        // The Intent token is the authoritative identity of this dispatch. Write it even when
        // launch.cfg is missing/malformed/too large so the App can still map its own token to
        // this failure instead of falling back to an ambiguous tokenless receipt.
        val token = canonicalUuid(intent?.getStringExtra(LaunchContract.OCS2_LAUNCH_TOKEN)) ?: return false
        val directory = File(filesDir, OCS2_RUNTIME_DIR)
        if (!directory.isDirectory && !directory.mkdirs()) return false
        val target = AtomicFile(File(directory, "launch-error.txt"))
        val stream = try { target.startWrite() } catch (_: Exception) { return false }
        return try {
            val code = when (stage) {
                1 -> "preflight"
                2 -> "library"
                else -> "entrypoint"
            }
            stream.write("code=$code\ntoken=$token\nreported=1\n".toByteArray(StandardCharsets.UTF_8))
            target.finishWrite(stream)
            true
        } catch (_: Exception) {
            target.failWrite(stream)
            false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        EnginePlayerOrientation.followSensorOnCreate(this)
        diagnosticContext = DiagnosticContext.fromIntent(intent)
        val launchConfig = File(File(filesDir, OCS2_RUNTIME_DIR), "launch.cfg")
        val expectedToken = canonicalUuid(intent?.getStringExtra(LaunchContract.OCS2_LAUNCH_TOKEN))
        val tokenMatches = expectedToken != null &&
            launchConfig.isFile &&
            launchConfig.length() <= LaunchContract.OCS2_LAUNCH_CONFIG_MAX_BYTES &&
            readLaunchToken() == expectedToken
        if (tokenMatches) {
            NativeRuntimePack.withOcs2Libraries(this) { paths ->
                cachedLibraryPair = paths?.let { validateLibraryPair(it.first, it.second) }
                startupAllowed = cachedLibraryPair != null
                if (startupAllowed) Diagnostics.bindHost(diagnosticContext)
                super.onCreate(savedInstanceState)
            }
        } else {
            super.onCreate(savedInstanceState)
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setupWindowChrome()
        if (startupAllowed) {
            startupController = EngineSurfaceStartupController(this).also {
                it.attachToWindow()
                startupSurfaceHolder?.takeIf { holder -> holder.surface.isValid }
                    ?.let { holder -> it.onNativeSurfaceCreated(holder) }
            }
        } else {
            // The loader records the rejection; the App rechecks files/ocs2/launch-error.txt.
            finish()
        }
    }

    override fun onResume() {
        super.onResume()
        EnginePlayerOrientation.applyLocked(this)
        startupController?.onResume()
        requestAudioFocus()
        hideSystemBars()
    }

    override fun onPause() {
        startupController?.onPause()
        abandonAudioFocus()
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        startupController?.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        startupSurfaceHolder = holder
        super.surfaceCreated(holder)
        hideSystemBars()
        startupController?.onNativeSurfaceCreated(holder)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        startupSurfaceHolder = holder
        super.surfaceChanged(holder, format, width, height)
        startupController?.onNativeSurfaceChanged(holder)
    }

    override fun surfaceRedrawNeeded(holder: SurfaceHolder) {
        startupSurfaceHolder = holder
        super.surfaceRedrawNeeded(holder)
        startupController?.onNativeSurfaceRedrawNeeded(holder)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        if (startupSurfaceHolder === holder) startupSurfaceHolder = null
        super.surfaceDestroyed(holder)
        startupController?.onNativeSurfaceDestroyed(holder)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        EngineHostDiagnostic.recordAdmission(intent, rejected = true)
        writeBusyReceipt(intent)
        Toast.makeText(this, getString(R.string.engine_another_game_running), Toast.LENGTH_SHORT).show()
    }

    /** Rejecting a second launch of the running singleInstance host: leave a token-associated receipt. */
    private fun writeBusyReceipt(intent: Intent?) {
        val token = canonicalUuid(intent?.getStringExtra(LaunchContract.OCS2_LAUNCH_TOKEN)) ?: return
        val directory = File(filesDir, OCS2_RUNTIME_DIR)
        if (!directory.isDirectory && !directory.mkdirs()) return
        val target = AtomicFile(File(directory, "launch-error.txt"))
        val stream = try { target.startWrite() } catch (_: Exception) { return }
        try {
            stream.write("code=busy\ntoken=$token\nreported=1\n".toByteArray(StandardCharsets.UTF_8))
            target.finishWrite(stream)
        } catch (_: Exception) {
            target.failWrite(stream)
        }
    }

    /**
     * Called by the ocs2 native thread through JNI. Confirmation delivers the text through the
     * instance native method [nativeText]; cancellation keeps the engine's current buffer because
     * ocs2 never blocks on `cs2_player::text_prompt::take()` (the FES dialog polls for an answer).
     */
    @Keep
    fun promptText(title: String, current: String) {
        runOnUiThread {
            if (isFinishing || isDestroyed || destroyed) return@runOnUiThread
            promptDialog?.let { old ->
                promptDialog = null
                runCatching { old.dismiss() }
            }
            val input = KrDialogStyle.createInput(this, current, InputType.TYPE_CLASS_TEXT).apply {
                setText(current)
                selectAll()
            }
            val answer = AtomicReference<String?>()
            fun submit(value: String) {
                if (!answer.compareAndSet(null, value)) return
                if (isFinishing || isDestroyed || destroyed) return
                nativeText(value)
            }
            val dialog = KrDialogStyle.createDialog(
                this,
                title.takeIf { it.isNotEmpty() },
                null,
                input,
                arrayOf(
                    EngineUiText.get(this, R.string.engine_ok),
                    EngineUiText.get(this, R.string.engine_cancel),
                ),
                true,
                true,
            ) { _, which ->
                if (which == 0) submit(input.text.toString())
            }
            input.setOnEditorActionListener { _, action, _ ->
                if (action != EditorInfo.IME_ACTION_DONE) return@setOnEditorActionListener false
                dialog.dismiss()
                submit(input.text.toString())
                true
            }
            KrDialogStyle.focusInput(dialog, input)
            promptDialog = dialog
            dialog.setOnDismissListener { if (promptDialog === dialog) promptDialog = null }
            dialog.show()
        }
    }

    /**
     * Called by the ocs2 native thread through JNI. The native caller often exits right after
     * this returns, so a non-UI caller waits until the user confirms/closes the notice (or the
     * Activity is destroyed). A UI-thread caller only shows the dialog to avoid deadlock.
     */
    @Keep
    fun showMessage(message: String) {
        if (isFinishing || isDestroyed || destroyed) return
        val onMain = Looper.myLooper() == Looper.getMainLooper()
        val request = MessageRequest()
        val previous: MessageRequest?
        synchronized(messageLock) {
            previous = pendingMessage
            pendingMessage = request
        }
        if (previous != null) {
            completeMessage(previous)
            runOnUiThread { dismissMessage(previous) }
        }
        runOnUiThread {
            if (isFinishing || isDestroyed || destroyed) {
                completeMessage(request)
                return@runOnUiThread
            }
            val stillPending = synchronized(messageLock) { pendingMessage === request }
            if (!stillPending) {
                completeMessage(request)
                return@runOnUiThread
            }
            messageDialog?.let { old ->
                messageDialog = null
                runCatching { old.dismiss() }
            }
            try {
                val dialog = KrDialogStyle.createDialog(
                    this,
                    null,
                    message,
                    null,
                    arrayOf(EngineUiText.get(this, R.string.engine_ok)),
                    true,
                    true,
                ) { _, _ -> }
                dialog.setOnDismissListener {
                    if (messageDialog === dialog) messageDialog = null
                    completeMessage(request)
                }
                request.dialog = dialog
                messageDialog = dialog
                dialog.show()
            } catch (_: RuntimeException) {
                val failed = messageDialog
                messageDialog = null
                if (failed != null) runCatching { failed.dismiss() }
                completeMessage(request)
            }
        }
        if (!onMain) {
            if (destroyed || isFinishing || isDestroyed) {
                completeMessage(request)
                return
            }
            try {
                request.latch.await()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                runOnUiThread { dismissMessage(request) }
            }
        }
    }

    /**
     * Host-mode single exit callback from the ocs2 native thread. Exit code 0 records a normal
     * termination; non-zero records the startup failure, fails the loading overlay while it is
     * still visible and finishes the Activity.
     */
    @Keep
    fun finishFromNative(exitCode: Int) {
        runOnUiThread {
            if (isFinishing || isDestroyed || destroyed) return@runOnUiThread
            if (exitCode == 0) {
                normalExit = true
                if (!terminationRecorded) {
                    terminationRecorded = true
                    Diagnostics.recordTermination(diagnosticContext, DiagnosticTermination.NORMAL)
                }
            } else {
                nativeStartupFailed = true
                EngineHostDiagnostic.ENGINE_OCS2_STARTUP_FAILED.record(diagnosticContext)
            }
            finish()
        }
    }

    /** Called by the ocs2 native bridge when the FES text input is confirmed. */
    @Keep
    private external fun nativeText(text: String)

    private fun completeMessage(request: MessageRequest) {
        if (!request.finished.compareAndSet(false, true)) return
        synchronized(messageLock) {
            if (pendingMessage === request) pendingMessage = null
        }
        request.latch.countDown()
    }

    private fun dismissMessage(request: MessageRequest) {
        completeMessage(request)
        val dialog = request.dialog
        request.dialog = null
        if (dialog != null) {
            if (messageDialog === dialog) messageDialog = null
            runCatching { dialog.dismiss() }
        }
    }

    private fun dismissDialogs() {
        promptDialog?.let { dialog ->
            promptDialog = null
            runCatching { dialog.dismiss() }
        }
        val pending = synchronized(messageLock) {
            val current = pendingMessage
            pendingMessage = null
            current
        }
        if (pending != null) {
            if (pending.finished.compareAndSet(false, true)) pending.latch.countDown()
            val dialog = pending.dialog
            pending.dialog = null
            if (dialog != null) {
                if (messageDialog === dialog) messageDialog = null
                runCatching { dialog.dismiss() }
            }
        }
        messageDialog?.let { dialog ->
            messageDialog = null
            runCatching { dialog.dismiss() }
        }
    }

    override fun onDestroy() {
        destroyed = true
        // 划掉任务时 NativeActivity 可能一直等待原生线程。仅在已开始销毁的独立宿主内兜底，
        // 切到后台或锁屏不启动计时。正常路径仍由 finally 立即结束本进程。
        if (isFinishing && !normalExit && startupAllowed && !loaderFailed) {
            kotlin.concurrent.thread(name = "Ocs2Exit", isDaemon = true) {
                Thread.sleep(2_000)
                Process.killProcess(Process.myPid())
            }
        }
        try {
            abandonAudioFocus()
            dismissDialogs()
            startupController?.dispose()
            startupController = null
            startupSurfaceHolder = null
            cachedLibraryPair = null
            super.onDestroy()
        } finally {
            if (!terminationRecorded) {
                terminationRecorded = true
                when {
                    loaderFailed || !startupAllowed || nativeStartupFailed ->
                        Diagnostics.recordTermination(diagnosticContext, DiagnosticTermination.STARTUP_FAILED)
                    normalExit || isFinishing ->
                        Diagnostics.recordTermination(diagnosticContext, DiagnosticTermination.NORMAL)
                }
            }
            Ocs2KernelStore.files.releaseHost(this)
            Process.killProcess(Process.myPid())
        }
    }

    private fun readLaunchToken(): String? {
        val config = File(File(filesDir, OCS2_RUNTIME_DIR), "launch.cfg")
        if (!config.isFile || config.length() > LaunchContract.OCS2_LAUNCH_CONFIG_MAX_BYTES) return null
        return try {
            val limit = LaunchContract.OCS2_LAUNCH_CONFIG_MAX_BYTES
            val text = config.inputStream().use { input ->
                val bytes = ByteArray(limit + 1)
                var size = 0
                while (size < bytes.size) {
                    val count = input.read(bytes, size, bytes.size - size)
                    if (count < 0) break
                    size += count
                }
                if (size > limit) null else String(bytes, 0, size, StandardCharsets.UTF_8)
            } ?: return null
            text.lines()
                .firstOrNull { it.startsWith("token=") }
                ?.substringAfter("token=")
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
        } catch (_: Exception) {
            null
        }
    }

    private fun canonicalUuid(value: String?): String? {
        if (value.isNullOrEmpty()) return null
        return runCatching { UUID.fromString(value).toString() }.getOrNull()?.takeIf { it == value }
    }

    private fun setupWindowChrome() {
        audioManager = runCatching { getSystemService(AudioManager::class.java) }.getOrNull()
        focusRequest = runCatching {
            AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_GAME)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build(),
                )
                .setOnAudioFocusChangeListener(audioFocusListener)
                .build()
        }.getOrNull()
        hideSystemBars()
        keepSystemBarsHidden()
    }

    private fun requestAudioFocus() {
        val manager = audioManager ?: return
        val request = focusRequest ?: return
        runCatching { manager.requestAudioFocus(request) }
            .onSuccess { result -> Log.i(TAG, "audio focus request: $result") }
    }

    private fun abandonAudioFocus() {
        val manager = audioManager ?: return
        val request = focusRequest ?: return
        runCatching { manager.abandonAudioFocusRequest(request) }
            .onSuccess { result -> Log.i(TAG, "audio focus abandon: $result") }
    }

    @Suppress("DEPRECATION")
    private fun hideSystemBars() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val controller = window.insetsController ?: return
            controller.systemBarsBehavior =
                WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsets.Type.systemBars())
        } else {
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    or View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                )
        }
    }

    private fun keepSystemBarsHidden() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        window.decorView.setOnApplyWindowInsetsListener { view, insets ->
            val shown = insets.isVisible(WindowInsets.Type.navigationBars()) ||
                insets.isVisible(WindowInsets.Type.statusBars())
            if (shown && hasWindowFocus()) {
                view.post { hideSystemBars() }
            }
            view.onApplyWindowInsets(insets)
        }
    }

    private class MessageRequest {
        val latch = CountDownLatch(1)
        val finished = AtomicBoolean(false)
        @Volatile var dialog: Dialog? = null
    }

    private companion object {
        const val TAG = "Ocs2Activity"
        const val OCS2_RUNTIME_DIR = "ocs2"
        const val ENGINE_LIBRARY_NAME = "libcs2_player_android.so"
        const val CXX_LIBRARY_NAME = "libc++_shared.so"
    }
}
