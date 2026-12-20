package com.sultanmiem.pepsiman

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.graphics.Color
import android.graphics.Typeface

class MainActivity : Activity() {
    private val prefs by lazy { getSharedPreferences("pepsiman_setup", MODE_PRIVATE) }
    private lateinit var biosStatus: TextView
    private lateinit var gameStatus: TextView
    private var coreLoaded = false
    private var coreError: String? = null

    companion object {
        private const val PICK_BIOS = 1001
        private const val PICK_GAME = 1002
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            System.loadLibrary("swanstation_libretro_android")
            coreLoaded = true
        } catch (error: UnsatisfiedLinkError) {
            coreError = error.message
        }
        buildScreen()
        refreshStatuses()
    }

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
            chooseFile(PICK_BIOS, "اختر ملف BIOS")
        }, buttonParams())
        page.addView(biosStatus, matchWrap())
        page.addView(spacer(8))
        page.addView(actionButton("اختيار ملف اللعبة", Color.rgb(25, 105, 190)) {
            chooseFile(PICK_GAME, "اختر ملف اللعبة")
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
            text = if (coreLoaded) {
                "SwanStation native core: LOADED • Libretro frontend integration pending"
            } else {
                "SwanStation native core failed to load: ${coreError ?: "unknown error"}"
            }
            textSize = 11f
            setTextColor(if (coreLoaded) Color.rgb(100, 210, 140) else Color.LTGRAY)
            gravity = Gravity.CENTER
            setPadding(8, 18, 8, 0)
        }
        page.addView(note, matchWrap())
        setContentView(page)
    }

    private fun chooseFile(requestCode: Int, title: String) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_TITLE, title)
        }
        startActivityForResult(intent, requestCode)
    }

    @Deprecated("Using the activity result callback keeps this starter compatible with the minimal dependency setup.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK || data?.data == null) return
        val uri: Uri = data.data!!
        val key = if (requestCode == PICK_BIOS) "bios_uri" else if (requestCode == PICK_GAME) "game_uri" else return
        val flags = data.flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        try { contentResolver.takePersistableUriPermission(uri, flags) } catch (_: SecurityException) {}
        prefs.edit().putString(key, uri.toString()).apply()
        refreshStatuses()
    }

    private fun refreshStatuses() {
        biosStatus.text = if (prefs.contains("bios_uri")) "BIOS: تم اختيار الملف" else "BIOS: لم يتم الاختيار بعد"
        gameStatus.text = if (prefs.contains("game_uri")) "اللعبة: تم اختيار الملف" else "اللعبة: لم يتم الاختيار بعد"
    }

    private fun showCoreNotice() {
        val message = if (coreLoaded) {
            "تم تحميل مكتبة SwanStation بنجاح. ما زلنا نحتاج ربط Libretro frontend بالصورة والصوت وأزرار التحكم قبل تشغيل اللعبة."
        } else {
            "تعذر تحميل مكتبة SwanStation native core. أعد بناء APK وافحص سجل البناء."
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
