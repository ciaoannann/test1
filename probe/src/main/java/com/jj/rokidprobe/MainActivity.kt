package com.jj.rokidprobe

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.text.InputType
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * 用 root 去看 Hi Rokid 自己存了哪些跟眼鏡電量、充電有關的資料。
 * 只看、不改。報告裡放的是：檔案名稱和大小、設定檔的欄位名稱、
 * 字眼裡帶 battery / charge 的那幾行、以及 Hi Rokid 寫到系統紀錄裡帶這些字眼的行。
 * 其他欄位的內容（帳號、登入憑證之類）不會抄進報告。
 */
class MainActivity : Activity() {

    private lateinit var out: TextView
    private lateinit var btnRun: Button
    private var report = ""

    private val script = """
P=com.rokid.sprite.global.aiapp
D=/data/data/${'$'}P
K='batter|charg'
echo "== 身分（要看到 uid=0 才是 root）=="
id | cut -c1-24
echo
echo "== Hi Rokid 的資料夾 =="
ls -la ${'$'}D 2>&1 | head -40
for s in shared_prefs files databases mmkv; do
  [ -e ${'$'}D/${'$'}s ] || continue
  echo
  echo "== ${'$'}s 裡的檔案 =="
  ls -laR ${'$'}D/${'$'}s 2>&1 | head -150
done
echo
echo "== 設定檔的欄位名稱（只有名稱，沒有內容）=="
for f in ${'$'}D/shared_prefs/*.xml; do
  [ -f "${'$'}f" ] || continue
  echo "-- ${'$'}{f##*/}"
  grep -o 'name="[^"]*"' "${'$'}f" | cut -c1-80 | head -80
done
echo
echo "== 設定檔裡帶 battery / charge 的整行 =="
grep -iE "${'$'}K" ${'$'}D/shared_prefs/*.xml 2>/dev/null | cut -c1-240 | head -40
echo
echo "== 其他檔案裡出現的 battery / charge 字眼（只有字眼）=="
find ${'$'}D -type f -size -8192k 2>/dev/null | grep -v '/shared_prefs/' | grep -vE '/(cache|code_cache|lib|app_webview|app_textures)/' | head -400 | while read f; do
  r=${'$'}(grep -a -o -iE "[A-Za-z_.]{0,24}(${'$'}K)[A-Za-z_]{0,24}" "${'$'}f" 2>/dev/null | sort -u | head -12 | tr '\n' ' ')
  [ -n "${'$'}r" ] && echo "${'$'}{f#${'$'}D/}: ${'$'}r"
done
echo
echo "== Hi Rokid 正在跑的程序 =="
ps -A 2>/dev/null | grep -i rokid | awk '{print ${'$'}2, ${'$'}NF}'
echo
echo "== Hi Rokid 寫到系統紀錄裡、帶電量/充電字眼的行 =="
for pid in ${'$'}(ps -A 2>/dev/null | grep -i rokid | awk '{print ${'$'}2}'); do
  logcat -d --pid=${'$'}pid -t 6000 2>/dev/null | grep -iE "${'$'}K|电量|充电|電量|充電" | cut -c1-260 | tail -40
done
echo
echo "== 手機藍牙知道的電量 =="
dumpsys bluetooth_manager 2>/dev/null | grep -iE "${'$'}K" | sed -E 's/([0-9A-Fa-f]{2}:){4}/XX:XX:XX:XX:/g' | cut -c1-200 | head -30
echo
echo "== 結束 =="
""".trimIndent()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad * 2, pad, pad)
        }
        root.addView(TextView(this).apply {
            text = "Rokid 探測\n\n用 root 看 Hi Rokid 存了哪些跟眼鏡電量、充電有關的資料。只看不改。\n" +
                "請做兩次：一次眼鏡沒在充電，一次眼鏡插著充電。兩次都寄出，比一比就知道哪一項是充電狀態。\n" +
                "按下去之後，手機會問要不要給 root 權限，請允許。"
            textSize = 15f
        })
        btnRun = Button(this).apply {
            text = "開始找"
            setOnClickListener { run() }
        }
        root.addView(btnRun, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(Button(this).apply {
            text = "用 Gmail 把報告寄給自己"
            setOnClickListener { send(false) }
            setOnLongClickListener { send(true); true }
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        out = TextView(this).apply {
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        root.addView(ScrollView(this).apply { addView(out) }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        setContentView(root)
    }

    private fun run() {
        btnRun.isEnabled = false
        out.text = "正在找，大概十幾秒…"
        Thread {
            val text = try {
                val p = ProcessBuilder("su").redirectErrorStream(true).start()
                p.outputStream.use { it.write((script + "\nexit\n").toByteArray()) }
                val sb = StringBuilder()
                val reader = Thread {
                    try {
                        p.inputStream.bufferedReader().forEachLine { if (sb.length < 200_000) sb.append(it).append('\n') }
                    } catch (_: Exception) {
                    }
                }
                reader.start()
                if (!p.waitFor(90, TimeUnit.SECONDS)) {
                    p.destroy()
                    sb.append("\n（超過 90 秒，先停下來，以上是找到的部分）\n")
                }
                reader.join(2000)
                if (sb.isBlank()) "沒有拿到任何內容。可能是 root 權限被拒絕了。" else sb.toString()
            } catch (e: Exception) {
                "跑不起來：${e.javaClass.simpleName} ${e.message}\n這台手機可能沒有 su，或是 root 權限沒有給這個 App。"
            }
            val stamp = SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date())
            report = "Rokid 探測報告 $stamp\n\n$text"
            runOnUiThread {
                out.text = report
                btnRun.isEnabled = true
            }
        }.start()
    }

    private fun send(askAgain: Boolean) {
        if (report.isEmpty()) {
            Toast.makeText(this, "先按「開始找」", Toast.LENGTH_SHORT).show()
            return
        }
        val prefs = getSharedPreferences("probe", MODE_PRIVATE)
        val saved = prefs.getString("email", "") ?: ""
        if (saved.isEmpty() || askAgain) {
            val input = EditText(this).apply {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
                setText(saved)
                hint = "你自己的 Gmail"
            }
            AlertDialog.Builder(this)
                .setTitle("報告要寄到哪個信箱？")
                .setMessage("填你自己的信箱，只會記在這支手機裡。之後要改，長按寄信那顆按鈕。")
                .setView(input)
                .setPositiveButton("好") { _, _ ->
                    val a = input.text.toString().trim()
                    if (a.contains("@")) {
                        prefs.edit().putString("email", a).apply()
                        mail(a)
                    }
                }
                .setNegativeButton("取消", null)
                .show()
            return
        }
        mail(saved)
    }

    private fun mail(to: String) {
        val i = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_EMAIL, arrayOf(to))
            putExtra(Intent.EXTRA_SUBJECT, report.lineSequence().first())
            putExtra(Intent.EXTRA_TEXT, report.take(180_000))
            setPackage("com.google.android.gm")
        }
        try {
            startActivity(i)
        } catch (e: Exception) {
            i.setPackage(null)
            startActivity(Intent.createChooser(i, "寄出報告"))
        }
    }
}
