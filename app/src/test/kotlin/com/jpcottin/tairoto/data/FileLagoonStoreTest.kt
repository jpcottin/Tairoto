package com.jpcottin.tairoto.data

import com.jpcottin.tairoto.world.EntityIdAllocator
import com.jpcottin.tairoto.world.Population
import com.jpcottin.tairoto.world.TankSize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.random.Random

class FileLagoonStoreTest {
    @get:Rule val folder = TemporaryFolder()

    private val scene = Population.defaultScene(TankSize(190f, 420f, 55f), EntityIdAllocator(0), Random(2))

    @Test fun `nothing saved yet reads as no lagoon`() = runTest {
        assertNull(FileLagoonStore(folder.root, Dispatchers.Unconfined).load())
    }

    @Test fun `a saved lagoon reads back the same, and the temporary file is gone`() = runTest {
        val store = FileLagoonStore(File(folder.root, "new/dir"), Dispatchers.Unconfined)
        store.save(scene)
        assertEquals(scene, store.load())
        store.save(scene.copy(creatures = scene.creatures.drop(3)))
        assertEquals(scene.creatures.size - 3, store.load()!!.creatures.size)
        assertEquals(listOf(FileLagoonStore.FILE_NAME), File(folder.root, "new/dir").list()!!.toList())
    }

    @Test fun `a damaged file reads as no lagoon, and clearing forgets it`() = runTest {
        val store = FileLagoonStore(folder.root, Dispatchers.Unconfined)
        File(folder.root, FileLagoonStore.FILE_NAME).writeText("{\"version\":1,\"scene\":{\"si")
        assertNull(store.load())
        store.save(scene)
        store.clear()
        assertNull(store.load())
    }

    @Test fun `an unreadable lagoon is kept aside, not saved over`() = runTest {
        val store = FileLagoonStore(folder.root, Dispatchers.Unconfined)
        // Saved by a newer version of the app, say.
        val newer = """{"version":99,"scene":{}}"""
        File(folder.root, "lagoon.json").writeText(newer)
        assertNull(store.load())
        store.save(scene)
        assertEquals(newer, File(folder.root, "lagoon.json.unreadable").readText())
        assertEquals(scene, store.load())
    }

    @Test fun `saves that overlap leave one whole lagoon, the last one`() = runBlocking {
        val store = FileLagoonStore(folder.root, Dispatchers.IO)
        val scenes = (1..12).map { n -> scene.copy(creatures = scene.creatures.take(n % 3)) }
        scenes.map { s -> launch(Dispatchers.Default) { store.save(s) } }.joinAll()
        val back = store.load()
        assertTrue("a whole lagoon: $back", back in scenes)
        assertEquals(listOf(FileLagoonStore.FILE_NAME), folder.root.list()!!.toList())
    }
}
