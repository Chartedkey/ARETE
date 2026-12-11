package io.github.chartedkey.arete.watchlab

import android.app.Activity
import android.content.Intent
import android.content.SharedPreferences
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.FileProvider
import java.io.File
import java.text.DateFormat
import java.util.zip.ZipFile
import org.json.JSONObject

class PhoneActivity : Activity() {
    private lateinit var list: LinearLayout
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> refresh() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val gap = (16 * resources.displayMetrics.density).toInt()
            setPadding(gap, gap, gap, gap)
        }
        setContentView(ScrollView(this).apply { addView(list) })
    }

    override fun onResume() {
        super.onResume()
        getSharedPreferences("inbox", 0).registerOnSharedPreferenceChangeListener(listener)
        refresh()
    }

    override fun onPause() {
        getSharedPreferences("inbox", 0).unregisterOnSharedPreferenceChangeListener(listener)
        super.onPause()
    }

    private fun refresh() {
        list.removeAllViews()
        list.addView(TextView(this).apply { text = "ARETE Watch Lab · полученные архивы"; textSize = 22f })
        list.addView(TextView(this).apply {
            text = getSharedPreferences("inbox", 0).getString("status", "Запустите экспорт диагностики на часах.")
        })
        inbox(this).listFiles().orEmpty().filter { it.extension == "zip" && digestPattern.matches(it.nameWithoutExtension) }
            .sortedByDescending(File::lastModified).forEach { file ->
                val date = DateFormat.getDateTimeInstance().format(file.lastModified())
                val part = readPart(file)
                val label = part?.let { " · часть ${it.first}/${it.second}" }.orEmpty()
                list.addView(Button(this).apply {
                    text = "Поделиться ZIP · $date$label · ${file.length() / 1024} КБ"
                    setOnClickListener {
                        val uri = FileProvider.getUriForFile(this@PhoneActivity, "$packageName.files", file)
                        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("application/zip")
                            .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
                            "Поделиться архивом"))
                    }
                })
                list.addView(Button(this).apply {
                    text = "Сохранить ZIP · $date$label"
                    setOnClickListener {
                        selectedFile = file.name
                        @Suppress("DEPRECATION")
                        startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).setType("application/zip")
                            .putExtra(Intent.EXTRA_TITLE, "ARETE-Watch-Lab-${file.name.take(12)}${part?.let { "-part-${it.first}-of-${it.second}" }.orEmpty()}.zip"), 9)
                    }
                })
            }
    }

    private fun readPart(file: File): Pair<Int, Int>? = runCatching {
        ZipFile(file).use { zip ->
            val manifest = zip.getEntry("manifest.json")
            if (manifest == null || manifest.size !in 1..16_384) return@use null
            val data = zip.getInputStream(manifest).bufferedReader().use manifestReader@{ reader ->
                val chars = CharArray(16_384)
                var count = 0
                while (count < chars.size) {
                    val read = reader.read(chars, count, chars.size - count)
                    if (read < 0) break
                    count += read
                }
                if (count < 0 || reader.read() != -1) return@manifestReader null
                JSONObject(String(chars, 0, count)).optJSONObject("rawArchive")
            } ?: return@use null
            val part = data.getInt("part")
            val total = data.getInt("parts")
            if (total > 1 && part in 1..total) part to total else null
        }
    }.getOrNull()

    private var selectedFile: String? = null

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("selected", selectedFile)
        super.onSaveInstanceState(outState)
    }

    override fun onRestoreInstanceState(savedInstanceState: Bundle) {
        super.onRestoreInstanceState(savedInstanceState)
        selectedFile = savedInstanceState.getString("selected")
    }

    @Deprecated("Uses the system document picker")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 9 || resultCode != RESULT_OK) return
        val file = selectedFile?.let { File(inbox(this), it) } ?: return
        val uri = data?.data ?: return
        Thread {
            val saved = runCatching {
                val destination = checkNotNull(contentResolver.openOutputStream(uri))
                destination.use { output -> file.inputStream().use { it.copyTo(output) } }
            }.isSuccess
            setInboxStatus(this, if (saved) "ZIP сохранён." else "Ошибка сохранения ZIP.")
        }.start()
    }
}
