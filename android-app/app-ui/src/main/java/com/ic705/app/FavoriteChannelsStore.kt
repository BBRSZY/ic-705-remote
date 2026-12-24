package com.ic705.app

import android.content.Context
import com.ic705.protocol.favorites.ChannelLibrary
import com.ic705.protocol.favorites.ChannelLibraryJson
import com.ic705.protocol.favorites.FavoriteChannel
import java.io.File

/**
 * App 内置中继/信道库（兼容旧版收藏夹）私有文件存储（`filesDir/favorite_channels.json`），
 * 完全独立于 IC-705 机内 MEMO 存储。
 */
class FavoriteChannelsStore(private val filesDir: File) {

    private val lock = Any()
    private val storeFile = File(filesDir, FILE_NAME)
    private val tempFile = File(filesDir, "$FILE_NAME.tmp")

    fun loadLibrary(): ChannelLibrary = synchronized(lock) {
        if (!storeFile.exists()) return ChannelLibrary()
        return runCatching {
            ChannelLibraryJson.decode(storeFile.readText(Charsets.UTF_8))
        }.getOrDefault(ChannelLibrary())
    }

    fun saveLibrary(library: ChannelLibrary) {
        synchronized(lock) {
            filesDir.mkdirs()
            val json = ChannelLibraryJson.encode(library)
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

    fun load(): List<FavoriteChannel> = loadLibrary().channels

    fun save(channels: List<FavoriteChannel>) {
        synchronized(lock) {
            val current = loadLibrary()
            saveLibrary(current.copy(channels = channels).normalized())
        }
    }

    companion object {
        const val FILE_NAME = "favorite_channels.json"

        fun fromContext(context: Context): FavoriteChannelsStore =
            FavoriteChannelsStore(context.applicationContext.filesDir)
    }
}
