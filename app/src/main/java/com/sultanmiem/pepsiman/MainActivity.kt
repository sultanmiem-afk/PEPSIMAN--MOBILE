package com.sultanmiem.pepsiman

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.graphics.Color
import android.graphics.Typeface
import android.database.Cursor
import android.provider.OpenableColumns
import android.graphics.Bitmap
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.widget.ImageView
import android.graphics.drawable.GradientDrawable
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : Activity() {
    private val prefs by lazy { getSharedPreferences("pepsiman_setup", MODE_PRIVATE) }
    private lateinit var biosStatus: TextView
    private lateinit var gameStatus: TextView
    private var coreInfo: String? = null
    private var coreError: String? = null
    private val coreLoaded: Boolean get() = coreInfo != null
    private lateinit var frameImage: ImageView
    private var frameBitmap: Bitmap? = null
    @Volatile private var latestFramePixels: IntArray? = null
    @Volatile private var latestFrameWidth = 0
    @Volatile private var latestFrameHeight = 0
    private val videoUpdatePending = AtomicBoolean(false)
    @Volatile private var emulationRunning = false
    @Volatile private var fastForwardHeld = false
    private var emulationThread: Thread? = null
    private var audioTrack: AudioTrack? = null
    private val audioQueue = ArrayBlockingQueue<ShortArray>(64)
    @Volatile private var audioRunning = false
    private var audioThread: Thread? = null

    companion object {
        private const val PICK_BIOS = 1001
        private const val PICK_GAME_FOLDER = 1002
        private val GAME_EXTENSIONS = setOf("cue", "bin", "chd", "iso", "img", "sub")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            System.loadLibrary("pepsiman_frontend")
            coreInfo = nativeCoreInfo()
        } catch (error: UnsatisfiedLinkError) {
            coreError = error.message
        }
        buildScreen()
        refreshStatuses()

        // Once BIOS and game have been configured, boot Pepsi Man automatically
        // on every subsequent app launch. First-time setup still uses the launch button.
        val savedGame = prefs.getString("game_path", null)?.let { File(it) }
        val savedBios = prefs.getString("bios_uri", null)
        if (savedGame?.isFile == true && !savedBios.isNullOrBlank()) {
            window.decorView.post { startEmulation() }
        }
    }

    private external fun nativeCoreInfo(): String
    private external fun nativeStart(systemDir: String, saveDir: String, gamePath: String): Boolean
    private external fun nativeRunFrame()
    private external fun nativeSaveState(): ByteArray?
    private external fun nativeLoadState(data: ByteArray): Boolean
    private external fun nativeStop()
    private external fun nativeSetButtonState(id: Int, pressed: Boolean)
    private external fun nativeSetThreadedRendering(enabled: Boolean)

    fun onNativeVideo(pixels: IntArray, width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        latestFramePixels = pixels
        latestFrameWidth = width
        latestFrameHeight = height
        // Keep at most one UI update queued so slow rendering cannot build a backlog.
        if (videoUpdatePending.compareAndSet(false, true)) {
            runOnUiThread {
                try {
                    if (::frameImage.isInitialized) {
                        val frame = latestFramePixels
                        val w = latestFrameWidth
                        val h = latestFrameHeight
                        if (frame != null && w > 0 && h > 0) {
                            var bitmap = frameBitmap
                            if (bitmap == null || bitmap.width != w || bitmap.height != h) {
                                bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                                frameBitmap = bitmap
                                frameImage.setImageBitmap(bitmap)
                            }
                            bitmap.setPixels(frame, 0, w, 0, 0, w, h)
                            frameImage.invalidate()
                        }
                    }
                } finally {
                    videoUpdatePending.set(false)
                }
            }
        }
    }

    fun onNativeAudio(samples: ShortArray) {
        if (audioRunning && samples.isNotEmpty()) {
            if (!audioQueue.offer(samples)) {
                audioQueue.poll()
                audioQueue.offer(samples)
            }
        }
    }

    private fun startAudioOutput() {
        val minBuffer = AudioTrack.getMinBufferSize(44100, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        val bufferBytes = maxOf(minBuffer * 8, 65536)
        audioTrack = AudioTrack(
            AudioManager.STREAM_MUSIC, 44100, AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_16BIT, bufferBytes, AudioTrack.MODE_STREAM
        ).apply { play() }
        audioQueue.clear()
        audioRunning = true
        audioThread = Thread {
            while (audioRunning || audioQueue.isNotEmpty()) {
                try {
                    val chunk = audioQueue.poll(100, TimeUnit.MILLISECONDS) ?: continue
                    var offset = 0
                    while (offset < chunk.size && audioRunning) {
                        val written = audioTrack?.write(chunk, offset, chunk.size - offset, AudioTrack.WRITE_BLOCKING) ?: 0
                        if (written <= 0) break
                        offset += written
                    }
                } catch (_: InterruptedException) {
                    if (!audioRunning) break
                }
            }
        }.apply { name = "PepsiMan-Audio"; start() }
    }

    private fun stopAudioOutput() {
        audioRunning = false
        audioThread?.interrupt()
        try { audioThread?.join(300) } catch (_: InterruptedException) {}
        audioThread = null
        audioQueue.clear()
        audioTrack?.pause()
        audioTrack?.flush()
        audioTrack?.release()
        audioTrack = null
    }

    private fun buildScreen() {
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            this.gravity = Gravity.CENTER
            setPadding(28, 24, 28, 24)
            setBackgroundColor(Color.rgb(12, 17, 27))
        }

        val title = TextView(this).apply {
            text = "PEPSI MAN"
            textSize = 34f
            setTextColor(Color.WHITE)
            typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
            gravity = Gravity.CENTER
        }
        val subtitle = TextView(this).apply {
            text = "PLAYSTATION 1  •  MOBILE"
            textSize = 13f
            setTextColor(Color.LTGRAY)
            gravity = Gravity.CENTER
        }

        biosStatus = statusText()
        gameStatus = statusText()
        frameImage = ImageView(this).apply {
            setBackgroundColor(Color.BLACK)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }

        page.addView(title, matchWrap())
        page.addView(subtitle, matchWrap())
        page.addView(spacer(22))
        page.addView(actionButton("اختيار ملف BIOS", Color.rgb(25, 105, 190)) {
            chooseBios()
        }, buttonParams())
        page.addView(biosStatus, matchWrap())
        page.addView(spacer(8))
        page.addView(actionButton("اختيار مجلد اللعبة (مرة واحدة)", Color.rgb(25, 105, 190)) {
            chooseGameFolder()
        }, buttonParams())
        page.addView(gameStatus, matchWrap())
        page.addView(spacer(18))
        val savedGame = prefs.getString("game_path", null)?.let { File(it) }
        val alreadyConfigured = savedGame?.isFile == true &&
            !prefs.getString("bios_uri", null).isNullOrBlank()
        if (alreadyConfigured) {
            val launching = TextView(this).apply {
                text = "جاري تشغيل PEPSI MAN..."
                textSize = 16f
                setTextColor(Color.rgb(100, 210, 140))
                gravity = Gravity.CENTER
                setPadding(8, 18, 8, 18)
            }
            page.addView(launching, matchWrap())
        } else {
            page.addView(actionButton("تشغيل Pepsi Man", Color.rgb(205, 35, 50)) {
                startEmulation()
            }, buttonParams())
        }
        page.addView(actionButton("إعدادات المحاكي", Color.rgb(45, 53, 68)) {
            showSettingsNotice()
        }, buttonParams())

        val note = TextView(this).apply {
            text = coreInfo?.let { "Native bridge connected: $it • Game frontend still in progress" }
                ?: "SwanStation native bridge failed: ${coreError ?: "unknown error"}"
            textSize = 11f
            setTextColor(if (coreInfo != null) Color.rgb(100, 210, 140) else Color.LTGRAY)
            gravity = Gravity.CENTER
            setPadding(8, 18, 8, 0)
        }
        page.addView(note, matchWrap())
        setContentView(page)
    }

    private fun chooseBios() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_TITLE, "اختر ملف BIOS")
        }
        startActivityForResult(intent, PICK_BIOS)
    }

    private fun chooseGameFolder() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        startActivityForResult(intent, PICK_GAME_FOLDER)
    }

    @Deprecated("Using activity result callback keeps this starter compatible with the minimal dependency setup.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK || data?.data == null) return
        val uri = data.data!!
        if (requestCode == PICK_BIOS) {
            val flags = data.flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            try { contentResolver.takePersistableUriPermission(uri, flags) } catch (_: SecurityException) {}
            prefs.edit().putString("bios_uri", uri.toString()).apply()
            refreshStatuses()
        } else if (requestCode == PICK_GAME_FOLDER) {
            val flags = data.flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            try { contentResolver.takePersistableUriPermission(uri, flags) } catch (_: SecurityException) {}
            gameStatus.text = "اللعبة: جارٍ نسخ ملفاتها وحفظها..."
            Thread {
                try {
                    val selected = importGameFolder(uri)
                    runOnUiThread {
                        prefs.edit().putString("game_path", selected.absolutePath).apply()
                        refreshStatuses()
                        android.app.AlertDialog.Builder(this)
                            .setTitle("تم حفظ اللعبة")
                            .setMessage("تم نسخ ملفات اللعبة إلى التطبيق. لن تحتاج لاختيارها مرة أخرى.")
                            .setPositiveButton("حسنًا", null)
                            .show()
                    }
                } catch (error: Exception) {
                    runOnUiThread {
                        gameStatus.text = "تعذر حفظ اللعبة"
                        android.app.AlertDialog.Builder(this)
                            .setTitle("تعذر استيراد اللعبة")
                            .setMessage(error.message ?: "تأكد أن المجلد يحتوي ملفات CUE/BIN أو CHD/ISO.")
                            .setPositiveButton("حسنًا", null)
                            .show()
                    }
                }
            }.start()
        }
    }

    private fun importGameFolder(treeUri: Uri): File {
        val rootId = DocumentsContract.getTreeDocumentId(treeUri)
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, rootId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE
        )
        val destination = File(filesDir, "games/pepsiman").apply {
            deleteRecursively()
            mkdirs()
        }
        val copied = mutableListOf<String>()
        contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
            val idColumn = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameColumn = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeColumn = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
            while (cursor.moveToNext()) {
                val name = cursor.getString(nameColumn) ?: continue
                val mime = cursor.getString(mimeColumn)
                if (mime == DocumentsContract.Document.MIME_TYPE_DIR) continue
                val extension = name.substringAfterLast('.', "").lowercase()
                if (extension !in GAME_EXTENSIONS) continue
                val documentId = cursor.getString(idColumn)
                val documentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, documentId)
                val output = File(destination, name)
                contentResolver.openInputStream(documentUri)?.use { input ->
                    FileOutputStream(output).use { out -> input.copyTo(out) }
                } ?: throw IllegalStateException("لم أستطع قراءة الملف: $name")
                copied.add(name)
            }
        } ?: throw IllegalStateException("تعذر قراءة المجلد المحدد")
        val cue = copied.firstOrNull { it.endsWith(".cue", ignoreCase = true) }
        val singleImage = copied.firstOrNull {
            it.substringAfterLast('.', "").lowercase() in setOf("chd", "iso", "img")
        }
        val mainFile = cue ?: singleImage
            ?: throw IllegalStateException("لم أجد ملف CUE أو CHD أو ISO في المجلد. تأكد أن ملفات BIN بجانب ملف CUE.")
        if (cue != null && copied.none { it.endsWith(".bin", ignoreCase = true) }) {
            throw IllegalStateException("وجدت ملف CUE لكن ملفات BIN غير موجودة في نفس المجلد.")
        }
        prefs.edit().putString("game_file_name", mainFile).apply()
        return File(destination, mainFile)
    }

    private fun refreshStatuses() {
        biosStatus.text = if (prefs.contains("bios_uri")) "BIOS: تم اختيار الملف" else "BIOS: لم يتم الاختيار بعد"
        val gamePath = prefs.getString("game_path", null)
        val gameFile = gamePath?.let { File(it) }
        gameStatus.text = if (gameFile?.exists() == true) {
            "اللعبة محفوظة: ${prefs.getString("game_file_name", gameFile.name)}"
        } else {
            "اللعبة: لم يتم اختيارها بعد"
        }
    }

    private fun startEmulation() {
        val gamePath = prefs.getString("game_path", null)?.let { File(it) }
        val biosUri = prefs.getString("bios_uri", null)?.let { Uri.parse(it) }
        if (gamePath?.exists() != true || biosUri == null) {
            android.app.AlertDialog.Builder(this)
                .setTitle("ملفات ناقصة")
                .setMessage("اختر ملف BIOS ومجلد اللعبة أولًا.")
                .setPositiveButton("حسنًا", null).show()
            return
        }
        if (!coreLoaded) {
            android.app.AlertDialog.Builder(this).setMessage("تعذر تحميل محرك SwanStation.").setPositiveButton("حسنًا", null).show()
            return
        }
        Thread {
            try {
                val biosDir = File(filesDir, "bios").apply { mkdirs() }
                val displayName = contentResolver.query(biosUri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                } ?: "bios.bin"
                val safeName = File(displayName).name
                val biosFile = File(biosDir, safeName)
                contentResolver.openInputStream(biosUri)?.use { input ->
                    FileOutputStream(biosFile).use { output -> input.copyTo(output) }
                } ?: throw IllegalStateException("تعذر قراءة ملف BIOS")
                val saves = File(filesDir, "saves").apply { mkdirs() }
                nativeSetThreadedRendering(prefs.getBoolean("threaded_rendering", true))
                startAudioOutput()
                val loaded = nativeStart(biosDir.absolutePath, saves.absolutePath, gamePath.absolutePath)
                if (!loaded) throw IllegalStateException("محرك SwanStation رفض ملف اللعبة أو لم يتمكن من تهيئة BIOS.")
                emulationRunning = true
                runOnUiThread {
                    window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    setContentView(createGameScreen())
                    hideSystemBars()
                }
                emulationThread = Thread {
                    while (emulationRunning) {
                        val start = System.nanoTime()
                        // Run two emulated frames per normal display interval for real 2x.
                        val framesThisTick = if (fastForwardHeld) 2 else 1
                        repeat(framesThisTick) {
                            if (emulationRunning) nativeRunFrame()
                        }
                        val elapsed = (System.nanoTime() - start) / 1_000_000
                        val delay = 16L - elapsed
                        if (delay > 0) try { Thread.sleep(delay) } catch (_: InterruptedException) {}
                    }
                }.apply { name = "PepsiMan-Emulation"; start() }
            } catch (error: Exception) {
                stopAudioOutput()
                runOnUiThread {
                    android.app.AlertDialog.Builder(this)
                        .setTitle("تعذر تشغيل اللعبة")
                        .setMessage(error.message ?: "حدث خطأ أثناء بدء المحاكي.")
                        .setPositiveButton("حسنًا", null).show()
                }
            }
        }.start()
    }

    private fun restartCurrentEmulation() {
        if (!emulationRunning) return
        emulationRunning = false
        fastForwardHeld = false
        Thread {
            try { emulationThread?.join(1500) } catch (_: InterruptedException) {}
            try { nativeStop() } catch (_: UnsatisfiedLinkError) {}
            stopAudioOutput()
            runOnUiThread { startEmulation() }
        }.apply { name = "PepsiMan-Restart"; start() }
    }

    private fun hideSystemBars() {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            )
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && emulationRunning) hideSystemBars()
    }

    override fun onDestroy() {
        emulationRunning = false
        fastForwardHeld = false
        emulationThread?.join(500)
        try { nativeStop() } catch (_: UnsatisfiedLinkError) {}
        stopAudioOutput()
        super.onDestroy()
    }


    private fun createGameScreen(): View {
        val screen = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        screen.addView(frameImage, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
        ))

        val saveStatesButton = TextView(this).apply {
            text = "💾"
            textSize = 25f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(14).toFloat()
                setColor(Color.argb(190, 28, 38, 55))
                setStroke(dp(1), Color.LTGRAY)
            }
            setOnClickListener { showSaveStatesMenu() }
        }
        screen.addView(saveStatesButton, FrameLayout.LayoutParams(dp(58), dp(48),
            Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(12) })

        val settingsButton = TextView(this).apply {
            text = "⚙"
            textSize = 25f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(14).toFloat()
                setColor(Color.argb(190, 28, 38, 55))
                setStroke(dp(1), Color.LTGRAY)
            }
            setOnClickListener { showSettingsNotice() }
        }
        screen.addView(settingsButton, FrameLayout.LayoutParams(dp(52), dp(48),
            Gravity.TOP or Gravity.RIGHT).apply { topMargin = dp(12); rightMargin = dp(14) })
        frameImage.scaleType = if (prefs.getString("aspect_mode", "fit") == "crop")
            ImageView.ScaleType.CENTER_CROP else ImageView.ScaleType.FIT_CENTER

        // Compact D-pad on the lower-left.
        val dpad = FrameLayout(this)
        val dpadSize = dp(190)
        val directionSize = dp(58)
        addControlButton(dpad, "▲", 4, Gravity.TOP or Gravity.CENTER_HORIZONTAL, directionSize, directionSize)
        addControlButton(dpad, "▼", 5, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL, directionSize, directionSize)
        addControlButton(dpad, "◀", 6, Gravity.CENTER_VERTICAL or Gravity.LEFT, directionSize, directionSize)
        addControlButton(dpad, "▶", 7, Gravity.CENTER_VERTICAL or Gravity.RIGHT, directionSize, directionSize)
        screen.addView(dpad, FrameLayout.LayoutParams(dpadSize, dpadSize, Gravity.BOTTOM or Gravity.LEFT).apply {
            leftMargin = dp(18)
            bottomMargin = dp(22)
        })

        // PlayStation face buttons in a diamond on the lower-right.
        val face = FrameLayout(this)
        val faceSize = dp(190)
        val faceButtonSize = dp(60)
        addControlButton(face, "△", 9, Gravity.TOP or Gravity.CENTER_HORIZONTAL, faceButtonSize, faceButtonSize)
        addControlButton(face, "×", 0, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL, faceButtonSize, faceButtonSize)
        addControlButton(face, "□", 1, Gravity.CENTER_VERTICAL or Gravity.LEFT, faceButtonSize, faceButtonSize)
        addControlButton(face, "○", 8, Gravity.CENTER_VERTICAL or Gravity.RIGHT, faceButtonSize, faceButtonSize)
        screen.addView(face, FrameLayout.LayoutParams(faceSize, faceSize, Gravity.BOTTOM or Gravity.RIGHT).apply {
            rightMargin = dp(18)
            bottomMargin = dp(22)
        })

        val middle = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        middle.addView(makeControlButton("SELECT", 2, 13f), LinearLayout.LayoutParams(dp(76), dp(38)).apply {
            rightMargin = dp(10)
        })
        middle.addView(makeControlButton("START", 3, 13f), LinearLayout.LayoutParams(dp(76), dp(38)).apply {
            leftMargin = dp(10)
        })
        screen.addView(middle, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        ).apply { bottomMargin = dp(28) })
        // Hold-to-fast-forward button: returns to normal speed immediately on release.
        val speedButton = TextView(this).apply {
            text = "2×"
            textSize = 20f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            alpha = 0.82f
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.rgb(180, 45, 35))
                setStroke(dp(2), Color.WHITE)
            }
            isClickable = true
            setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                        fastForwardHeld = true
                        alpha = 1.0f
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_UP -> {
                        fastForwardHeld = false
                        alpha = 0.82f
                        true
                    }
                    else -> true
                }
            }
        }
        screen.addView(speedButton, FrameLayout.LayoutParams(dp(58), dp(58), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = dp(82)
        })

        return screen
    }

    private fun addControlButton(
        parent: FrameLayout, label: String, buttonId: Int, gravity: Int,
        width: Int, height: Int
    ) {
        parent.addView(makeControlButton(label, buttonId, 24f),
            FrameLayout.LayoutParams(width, height, gravity))
    }

    private fun makeControlButton(label: String, buttonId: Int, textSize: Float): TextView {
        return TextView(this).apply {
            text = label
            this.textSize = textSize
            setTextColor(Color.WHITE)
            setGravity(Gravity.CENTER)
            alpha = 0.72f
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.rgb(35, 48, 67))
                setStroke(dp(2), Color.argb(210, 220, 230, 245))
            }
            isClickable = true
            isFocusable = true
            setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        nativeSetButtonState(buttonId, true)
                        alpha = 1.0f
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        nativeSetButtonState(buttonId, false)
                        alpha = 0.72f
                        true
                    }
                    else -> true
                }
            }
        }
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun saveStateFile(slot: Int): File =
        File(File(filesDir, "save_states").apply { mkdirs() }, "slot_$slot.state")

    private fun showSaveStatesMenu() {
        val slots = (1..5).map { slot ->
            val file = saveStateFile(slot)
            if (file.isFile) {
                val date = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault())
                    .format(java.util.Date(file.lastModified()))
                "الخانة $slot  •  $date"
            } else {
                "الخانة $slot  •  فارغة"
            }
        }.toTypedArray()

        android.app.AlertDialog.Builder(this)
            .setTitle("حالات الحفظ")
            .setItems(slots) { _, which ->
                val slot = which + 1
                val file = saveStateFile(slot)
                val options = arrayOf("حفظ في الخانة $slot", "تحميل الخانة $slot")
                android.app.AlertDialog.Builder(this)
                    .setTitle(slots[which])
                    .setItems(options) { _, action ->
                        if (action == 0) {
                            try {
                                val state = nativeSaveState()
                                    ?: throw IllegalStateException("المحرك لم يتمكن من إنشاء حالة الحفظ.")
                                file.writeBytes(state)
                                android.widget.Toast.makeText(this, "تم الحفظ في الخانة $slot", android.widget.Toast.LENGTH_SHORT).show()
                            } catch (error: Exception) {
                                android.app.AlertDialog.Builder(this)
                                    .setMessage(error.message ?: "تعذر حفظ الحالة.")
                                    .setPositiveButton("حسنًا", null).show()
                            }
                        } else {
                            if (!file.isFile) {
                                android.widget.Toast.makeText(this, "هذه الخانة فارغة", android.widget.Toast.LENGTH_SHORT).show()
                            } else {
                                try {
                                    val loaded = nativeLoadState(file.readBytes())
                                    if (!loaded) throw IllegalStateException("تعذر تحميل الحالة. قد تكون غير متوافقة مع إصدار المحرك الحالي.")
                                    android.widget.Toast.makeText(this, "تم تحميل الخانة $slot", android.widget.Toast.LENGTH_SHORT).show()
                                } catch (error: Exception) {
                                    android.app.AlertDialog.Builder(this)
                                        .setMessage(error.message ?: "تعذر تحميل حالة الحفظ.")
                                        .setPositiveButton("حسنًا", null).show()
                                }
                            }
                        }
                    }
                    .setNegativeButton("إلغاء", null)
                    .show()
            }
            .setNegativeButton("إغلاق", null)
            .show()
    }

    private fun showSettingsNotice() {
        val threaded = prefs.getBoolean("threaded_rendering", true)
        val crop = prefs.getString("aspect_mode", "fit") == "crop"
        val items = arrayOf(
            "تحسين الأداء: ${if (threaded) "مفعّل" else "متوقف"}",
            "نسبة الصورة: ${if (crop) "ملء الشاشة" else "4:3 دون قص"}",
            "الدقة الداخلية"
        )
        android.app.AlertDialog.Builder(this)
            .setTitle("إعدادات PEPSI MAN")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> {
                        val enabled = !prefs.getBoolean("threaded_rendering", true)
                        prefs.edit().putBoolean("threaded_rendering", enabled).apply()
                        if (emulationRunning) {
                            android.app.AlertDialog.Builder(this)
                                .setTitle("تم حفظ الإعداد")
                                .setMessage("تغيير وضع الأداء يحتاج إعادة تشغيل المحرك لتطبيقه.")
                                .setNegativeButton("لاحقًا", null)
                                .setPositiveButton("إعادة التشغيل الآن") { _, _ -> restartCurrentEmulation() }
                                .show()
                        } else {
                            nativeSetThreadedRendering(enabled)
                            android.widget.Toast.makeText(this, "سيُطبّق وضع الأداء عند تشغيل اللعبة", android.widget.Toast.LENGTH_SHORT).show()
                        }
                    }
                    1 -> {
                        val next = if (crop) "fit" else "crop"
                        prefs.edit().putString("aspect_mode", next).apply()
                        if (::frameImage.isInitialized) {
                            frameImage.scaleType = if (next == "crop")
                                ImageView.ScaleType.CENTER_CROP else ImageView.ScaleType.FIT_CENTER
                        }
                        android.widget.Toast.makeText(this,
                            if (next == "crop") "تم اختيار ملء الشاشة" else "تم اختيار نسبة 4:3 دون قص",
                            android.widget.Toast.LENGTH_SHORT).show()
                    }
                    2 -> android.app.AlertDialog.Builder(this)
                        .setTitle("الدقة الداخلية")
                        .setMessage("نسخة PEPSI MAN الحالية تستخدم العارض البرمجي، وخيار رفع الدقة الداخلية في SwanStation يعمل مع العارض العتادي. لذلك لن نعرض 2x أو 3x كأنها تعمل وهي لا تغيّر دقة اللعبة. نحتاج دمج العارض العتادي أولًا.")
                        .setPositiveButton("حسنًا", null)
                        .show()
                }
            }
            .setNegativeButton("إغلاق", null)
            .show()
    }

    private fun statusText() = TextView(this).apply {
        textSize = 12f
        setTextColor(Color.LTGRAY)
        gravity = Gravity.CENTER
        setPadding(4, 5, 4, 5)
    }

    private fun actionButton(label: String, color: Int, click: () -> Unit) =
        Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 15f
            setTextColor(Color.WHITE)
            setBackgroundColor(color)
            setOnClickListener { click() }
        }

    private fun spacer(height: Int) = View(this).apply { layoutParams = LinearLayout.LayoutParams(1, height) }
    private fun matchWrap() = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
    private fun buttonParams() = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 54).apply {
        topMargin = 4
        bottomMargin = 4
    }
}
