package com.ic705.app

import android.content.Context
import com.ic705.protocol.favorites.FavoriteChannel
import com.ic705.protocol.favorites.FavoriteChannelJson
import java.io.File

/**
 * 本地收藏夹私有文件存储（`filesDir/favorite_channels.json`），独立于 IC-705 机身存储。
 */
class FavoriteChannelsStore(private val filesDir: File) {

    private val lock = Any()
    private val storeFile = File(filesDir, FILE_NAME)
    private val tempFile = File(filesDir, "$FILE_NAME.tmp")

    fun load(): List<FavoriteChannel> = synchronized(lock) {
        if (!storeFile.exists()) return emptyList()
        return runCatching {
            FavoriteChannelJson.decodeList(storeFile.readText(Charsets.UTF_8))
        }.getOrDefault(emptyList())
    }

    fun save(channels: List<FavoriteChannel>) {
        synchronized(lock) {
            filesDir.mkdirs()
            val json = FavoriteChannelJson.encodeList(channels)
            tempFile.writeText(json, Charsets.UTF_8)
            if (storeFile.exists()) {
                storeFile.delete()
            }
            if (!tempFile.renameTo(storeFile)) {
                storeFile.writeText(json, Charsets.UTF_8)
                tempFile.delete()
            }
        }
    }

    companion object {
        const val FILE_NAME = "favorite_channels.json"

        fun fromContext(context: Context): FavoriteChannelsStore =
            FavoriteChannelsStore(context.applicationContext.filesDir)
    }
}
