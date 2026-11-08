package com.example.mabdtheque.sync

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import com.example.mabdtheque.data.Album
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

/**
 * Moteur de synchronisation via Firebase Realtime Database (API REST).
 * Chaque famille partage une "base" identifiée par un code d'accès ;
 * les albums sont synchronisés à la clé <baseUrl>/<code>/albums/<syncId>.
 */
object FirebaseSync {

    private const val PREFS = "sync_prefs"
    private const val KEY_URL = "base_url"
    private const val KEY_CODE = "access_code"

    fun getUrl(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_URL, "") ?: ""

    fun getCode(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_CODE, "") ?: ""

    fun isConfigured(context: Context): Boolean =
        getUrl(context).isNotBlank() && getCode(context).isNotBlank()

    fun saveConfig(context: Context, baseUrl: String, code: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_URL, baseUrl.trim().trimEnd('/'))
            .putString(KEY_CODE, code.trim())
            .apply()
    }

    /** Album distant avec ses métadonnées de synchro. */
    data class RemoteAlbum(
        val album: Album,
        val updatedAt: Long,
        val cover: String
    )

    // ---- JSON ----

    fun albumToJson(album: Album, coverBase64: String = ""): JSONObject = JSONObject().apply {
        put("syncId", album.syncId)
        put("seriesTitle", album.seriesTitle)
        put("albumTitle", album.albumTitle)
        put("volumeNumber", album.volumeNumber ?: JSONObject.NULL)
        put("volumeEnd", album.volumeEnd ?: JSONObject.NULL)
        put("volumeSuffix", album.volumeSuffix)
        put("author", album.author)
        put("artist", album.artist)
        put("colorist", album.colorist)
        put("publisher", album.publisher)
        put("publicationYear", album.publicationYear ?: JSONObject.NULL)
        put("isbn", album.isbn)
        put("isSigned", album.isSigned)
        put("owned", album.owned)
        put("category", album.category)
        put("notes", album.notes)
        put("cover", coverBase64)
        put("updatedAt", if (album.updatedAt > 0) album.updatedAt else System.currentTimeMillis())
    }

    private fun jsonToAlbum(json: JSONObject): Album = Album(
        syncId = json.optString("syncId", ""),
        seriesTitle = json.optString("seriesTitle", ""),
        albumTitle = json.optString("albumTitle", ""),
        volumeNumber = if (json.isNull("volumeNumber")) null
            else json.optInt("volumeNumber"),
        volumeEnd = if (json.isNull("volumeEnd")) null else json.optInt("volumeEnd"),
        volumeSuffix = json.optString("volumeSuffix", ""),
        author = json.optString("author", ""),
        artist = json.optString("artist", ""),
        colorist = json.optString("colorist", ""),
        publisher = json.optString("publisher", ""),
        publicationYear = if (json.isNull("publicationYear")) null
            else json.optInt("publicationYear"),
        isbn = json.optString("isbn", ""),
        isSigned = json.optBoolean("isSigned", false),
        owned = json.optBoolean("owned", true),
        category = json.optString("category", "BD"),
        coverPhotoPath = null,
        notes = json.optString("notes", ""),
        updatedAt = json.optLong("updatedAt", 0)
    )

    // ---- HTTP REST ----

    private fun request(
        url: String, method: String, body: String? = null
    ): String? {
        val conn = URL(url).openConnection() as HttpURLConnection
        return try {
            conn.requestMethod = method
            conn.connectTimeout = 10000
            conn.readTimeout = 15000
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                OutputStreamWriter(conn.outputStream).use { it.write(body) }
            }
            if (conn.responseCode !in 200..299) return null
            conn.inputStream?.bufferedReader()?.use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    /** Pousse (ou remplace) un album dans le cloud, avec sa couverture si elle existe. */
    fun pushAlbum(context: Context, album: Album): Boolean {
        if (!isConfigured(context) || album.syncId.isBlank()) return false
        val cover = coverToBase64(album.coverPhotoPath)
        val url = "${getUrl(context)}/${getCode(context)}/albums/${album.syncId}.json"
        return request(url, "PUT", albumToJson(album, cover).toString()) != null
    }

    /** Signale la suppression d'un album (pierre tombale) dans le cloud. */
    fun pushTombstone(context: Context, syncId: String): Boolean {
        if (!isConfigured(context) || syncId.isBlank()) return false
        val url = "${getUrl(context)}/${getCode(context)}/deletions/$syncId.json"
        return request(
            url, "PUT",
            JSONObject().put("deletedAt", System.currentTimeMillis()).toString()
        ) != null
    }

    data class PullResult(
        val albums: List<RemoteAlbum>,
        val deletedSyncIds: List<String>
    )

    /** Récupère tous les albums du cloud + les suppressions. */
    fun pullAll(context: Context): PullResult? {
        if (!isConfigured(context)) return null
        val base = "${getUrl(context)}/${getCode(context)}"
        val albumsJson = request("$base/albums.json", "GET") ?: return null
        val albums = ArrayList<RemoteAlbum>()
        if (albumsJson != "null") {
            val root = JSONObject(albumsJson)
            root.keys().forEach { key ->
                runCatching {
                    val obj = root.getJSONObject(key)
                    albums.add(
                        RemoteAlbum(
                            album = jsonToAlbum(obj),
                            updatedAt = obj.optLong("updatedAt", 0),
                            cover = obj.optString("cover", "")
                        )
                    )
                }
            }
        }
        val deleted = ArrayList<String>()
        val delJson = request("$base/deletions.json", "GET")
        if (delJson != null && delJson != "null") {
            val root = JSONObject(delJson)
            root.keys().forEach { deleted.add(it) }
        }
        return PullResult(albums, deleted)
    }

    fun newSyncId(): String = UUID.randomUUID().toString()

    // ---- Couvertures ----

    /** Compresse la couverture en JPEG (~600 px) encodé en base64 pour le cloud. */
    fun coverToBase64(path: String?): String {
        if (path.isNullOrBlank()) return ""
        val file = File(path)
        if (!file.exists()) return ""
        return runCatching {
            val bitmap = BitmapFactory.decodeFile(path) ?: return ""
            val maxSide = 600
            val scale = minOf(
                1f, maxSide.toFloat() / maxOf(bitmap.width, bitmap.height)
            )
            val scaled = if (scale < 1f) {
                Bitmap.createScaledBitmap(
                    bitmap,
                    (bitmap.width * scale).toInt().coerceAtLeast(1),
                    (bitmap.height * scale).toInt().coerceAtLeast(1),
                    true
                )
            } else bitmap
            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, 75, out)
            Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        }.getOrDefault("")
    }

    /** Enregistre une couverture reçue du cloud ; retourne le chemin du fichier local. */
    fun saveCoverFromBase64(context: Context, syncId: String, base64: String): String? {
        if (base64.isBlank()) return null
        return runCatching {
            val bytes = Base64.decode(base64, Base64.NO_WRAP)
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                ?: return null
            val dir = File(context.filesDir, "covers").apply { mkdirs() }
            val file = File(dir, "sync_${syncId}.jpg")
            file.outputStream().use {
                bitmap.compress(Bitmap.CompressFormat.JPEG, 85, it)
            }
            file.absolutePath
        }.getOrNull()
    }
}
