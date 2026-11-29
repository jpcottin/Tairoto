package com.jpcottin.tairoto.data

import com.jpcottin.tairoto.world.SavedLagoon
import com.jpcottin.tairoto.world.TankScene
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/** Where the lagoon is kept between launches: a file on a device, memory in tests. */
interface LagoonStore {
    /** The lagoon last saved, or null if there is none (or it could not be read: then it is kept aside, not lost). */
    suspend fun load(): TankScene?
    suspend fun save(scene: TankScene)
    suspend fun clear()
}

/**
 * The lagoon as a JSON file in the app's own storage. Written to a temporary
 * file and renamed over the old one, so a lagoon is never half saved: if the
 * app dies while writing, the previous one is still there.
 */
class FileLagoonStore(
    private val dir: File,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : LagoonStore {
    private val file = File(dir, FILE_NAME)

    override suspend fun load(): TankScene? = withContext(io) {
        try {
            if (!file.isFile) return@withContext null
            SavedLagoon.decode(file.readText()) ?: run {
                // There but unreadable (damaged, or saved by a newer version of the app): kept aside,
                // so the default lagoon that replaces it for now is not saved over the only copy.
                val aside = File(dir, "$FILE_NAME.unreadable")
                aside.delete()
                file.renameTo(aside)
                null
            }
        } catch (e: IOException) {
            null
        }
    }

    /** One save at a time: two overlapping ones would otherwise interleave, and the older could win. */
    private val saving = Mutex()

    override suspend fun save(scene: TankScene) = saving.withLock {
        withContext(io) {
            var tmp: File? = null
            try {
                dir.mkdirs()
                tmp = File.createTempFile(FILE_NAME, ".tmp", dir)
                FileOutputStream(tmp).use { out ->
                    out.write(SavedLagoon.encode(scene).toByteArray())
                    out.fd.sync() // on the disk before it takes the old one's place
                }
                if (!tmp.renameTo(file)) {
                    file.delete()
                    tmp.renameTo(file)
                }
            } catch (e: IOException) {
                // Out of space or storage gone: the lagoon carries on, unsaved this time.
                tmp?.delete()
            }
            Unit
        }
    }

    override suspend fun clear() = withContext(io) {
        file.delete()
        Unit
    }

    companion object {
        const val FILE_NAME = "lagoon.json"
    }
}

class InMemoryLagoonStore(var scene: TankScene? = null) : LagoonStore {
    var saves = 0
        private set

    override suspend fun load(): TankScene? = scene
    override suspend fun save(scene: TankScene) {
        this.scene = scene
        saves++
    }
    override suspend fun clear() {
        scene = null
    }
}
