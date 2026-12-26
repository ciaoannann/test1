package com.jj.glasstalk

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ContentProvider
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.widget.Toast
import java.io.File

/**
 * 找出手機裡最新一張「Rokid 眼鏡拍的」照片。
 * Hi Rokid 會自動把眼鏡拍的照片存進手機。不能拿「相簿第一張」：剛錄的螢幕、剛截的圖都會排在前面。
 * 只在 JJ 按了按鈕之後才會去找，平常不看照片。
 */
object RokidPhoto {

    class Found(val uri: Uri, val name: String, val folder: String, val takenAt: Long, val why: String) {
        /** 檔名裡的時間是眼鏡按下快門的時間；takenAt 是存進手機的時間。相減就是傳過來花多久。 */
        fun delayText(): String = try {
            val shot = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).parse(name.substring(4, 19))!!.time
            "，從按快門到存進手機 ${(takenAt - shot) / 1000} 秒"
        } catch (_: Throwable) { "" }
    }

    private val NAME = Regex("^img-\\d{8}-\\d{6}-.*\\.jpe?g$", RegexOption.IGNORE_CASE)
    private val HI_ROKID = setOf("com.rokid.sprite.global.aiapp", "com.rokid.sprite.aiapp")

    fun permission(): String =
        if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_IMAGES else Manifest.permission.READ_EXTERNAL_STORAGE

    fun allowed(context: Context): Boolean =
        context.checkSelfPermission(permission()) == PackageManager.PERMISSION_GRANTED

    /** 找不到就回 null。只記檔名和資料夾，不記照片內容。 */
    fun newest(context: Context, quiet: Boolean = false): Found? {
        val cols = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.RELATIVE_PATH,
            MediaStore.Images.Media.DATE_ADDED,
            MediaStore.Images.Media.OWNER_PACKAGE_NAME
        )
        var hit: Found? = null
        var seen = 0
        val same = ArrayList<String>()
        context.contentResolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cols, null, null,
            MediaStore.Images.Media.DATE_ADDED + " DESC, " + MediaStore.Images.Media._ID + " DESC"
        )?.use { c ->
            while (c.moveToNext() && seen < 400) {
                seen++
                val name = c.getString(1).orEmpty()
                val folder = c.getString(2).orEmpty()
                val owner = c.getString(4).orEmpty()
                // 只認 Hi Rokid 那個資料夾。12-26 紀錄：Rokid 探測存的鏡片截圖在 Pictures/RokidProbe，只看「rokid」會一起收進來
                val byFolder = folder.contains("Hi Rokid", ignoreCase = true)
                val byOwner = owner in HI_ROKID
                val byName = NAME.matches(name)
                if (!byFolder && !byOwner && !byName) continue
                val why = listOfNotNull(
                    if (byFolder) "資料夾" else null, if (byOwner) "Hi Rokid 存的" else null, if (byName) "檔名" else null
                ).joinToString("＋")
                same.add("$folder$name（$why）")
                if (hit == null) {
                    hit = Found(
                        ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, c.getLong(0)),
                        name, folder, c.getLong(3) * 1000L, why
                    )
                }
                if (same.size >= 5) break
            }
        }
        if (!quiet) DiagLog.add("照片", "看了最新 $seen 張，認出 Rokid 拍的：" + same.joinToString(" / ").ifEmpty { "沒有" })
        return hit
    }

    private fun box(context: Context) = File(context.cacheDir, "rokid-photo")
    fun file(context: Context) = File(box(context), "rokid.jpg")

    /** 複製一份到 GlassTalk 自己的暫存，交出去的是這一份，原本那張不動。 */
    fun copyOut(context: Context, found: Found): Long {
        box(context).mkdirs()
        val out = file(context)
        context.contentResolver.openInputStream(found.uri)!!.use { i -> out.outputStream().use { o -> i.copyTo(o) } }
        return out.length()
    }
}

/**
 * 系統選檔案的畫面，左邊那排清單裡的「Rokid 最新照片」。被點到就交出最新那張，馬上關掉，沒有自己的畫面。
 *
 * 這個入口別的 App 也看得到，所以要上鎖：只有剛在 GlassTalk 按過按鈕的那一小段時間、
 * 而且是系統選檔案的畫面（或 Claude 本身）叫的，才會交出照片。其他情況一律當成取消。
 */
class RokidPhotoActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setResult(RESULT_CANCELED)
        try {
            hand()
        } catch (t: Throwable) {
            DiagLog.error("照片", "交出照片時出錯", t)
        }
        finish()
    }

    private fun hand() {
        val from = callingPackage.orEmpty()
        if (from !in PICKERS || !PhotoAttach.armed()) {
            DiagLog.add("照片", "有人點了「Rokid 最新照片」，但不是從按鈕來的（來自 ${from.ifEmpty { "不明" }}），不交出")
            Toast.makeText(this, "請先在 GlassTalk 按「把最新的 Rokid 照片帶進通話」", Toast.LENGTH_LONG).show()
            return
        }
        val found = RokidPhoto.newest(this)
        if (found == null) {
            DiagLog.add("照片", "找不到 Rokid 拍的照片，沒有東西可以交")
            return
        }
        val size = RokidPhoto.copyOut(this, found)
        val uri = Uri.parse("content://" + RokidPhotoProvider.AUTHORITY + "/" + found.takenAt + "/" + Uri.encode(found.name))
        val data = Intent().setDataAndType(uri, "image/jpeg").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        data.clipData = ClipData.newRawUri(found.name, uri)
        setResult(RESULT_OK, data)
        PhotoAttach.handedOver = true
        DiagLog.add("照片", "已交出 ${found.name}，${size / 1024} KB")
    }

    private companion object {
        val PICKERS = setOf("com.google.android.documentsui", "com.android.documentsui", "com.anthropic.claude")
    }
}

/** 只給得出一個檔案：剛剛複製出來的那張照片。沒有對外開放，要有系統給的一次性許可才讀得到。 */
class RokidPhotoProvider : ContentProvider() {

    override fun onCreate(): Boolean = true
    override fun getType(uri: Uri): String = "image/jpeg"

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor {
        val f = RokidPhoto.file(context!!)
        val cols = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val row = MatrixCursor(cols, 1)
        row.addRow(cols.map {
            when (it) {
                OpenableColumns.DISPLAY_NAME -> uri.lastPathSegment ?: "rokid.jpg"
                OpenableColumns.SIZE -> f.length()
                "mime_type" -> "image/jpeg"
                else -> null
            }
        }.toTypedArray())
        return row
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("read only")
        return ParcelFileDescriptor.open(RokidPhoto.file(context!!), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?): Int = 0
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int = 0

    companion object {
        const val AUTHORITY = "com.jj.glasstalk.rokidphoto"
    }
}
