package com.sultanmiem.pepsiman

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.graphics.Color
import android.graphics.Typeface
import android.database.Cursor
import java.io.File
import java.io.FileOutputStream

class MainActivity : Activity() {
    private val prefs by lazy { getSharedPreferences("pepsiman_setup", MODE_PRIVATE) }
    private lateinit var biosStatus: TextView
    private lateinit var gameStatus: TextView
    private var coreInfo: String? = null
    private var coreError: String? = null
    private val coreLoaded: Boolean get() = coreInfo != null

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
    }

    private external fun nativeCoreInfo(): String

    private fun buildScreen() {
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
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
        page.addView(actionButton("تشغيل Pepsi Man", Color.rgb(205, 35, 50)) {
            showCoreNotice()
        }, buttonParams())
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

    private fun showCoreNotice() {
        val gamePath = prefs.getString("game_path", null)
        val hasGame = gamePath != null && File(gamePath).exists()
        val message = when {
            !hasGame -> "اختر مجلد اللعبة أولًا ليتم حفظ ملفات CUE/BIN أو CHD/ISO داخل التطبيق."
            !coreLoaded -> "تعذر تحميل مكتبة SwanStation native core. أعد بناء APK وافحص سجل البناء."
            else -> "تم حفظ اللعبة ومكتبة SwanStation متصلة. ما زلنا نحتاج إكمال Libretro frontend للصورة والصوت وأزرار التحكم قبل تشغيل اللعبة."
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("محرك المحاكاة")
            .setMessage(message)
            .setPositiveButton("حسنًا", null)
            .show()
    }

    private fun showSettingsNotice() {
        android.app.AlertDialog.Builder(this)
            .setTitle("إعدادات المحاكي")
            .setMessage("ستظهر إعدادات الرسوميات والصوت والتحكم والحفظ بعد اكتمال ربط Libretro frontend.")
            .setPositiveButton("حسنًا", null)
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
