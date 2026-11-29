package com.jpcottin.tairoto.world

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Where a creature is at the moment the lagoon is saved, so it comes back there. */
data class CreaturePlace(val at: Vec2, val depthMm: Float)

/** The scene with every creature where it is now rather than where it was released. */
fun TankScene.withPlaces(places: Map<EntityId, CreaturePlace>): TankScene = copy(
    creatures = creatures.map { c ->
        val p = places[c.id] ?: return@map c
        if (!p.at.x.isFinite() || !p.at.y.isFinite() || !p.depthMm.isFinite()) return@map c
        c.copy(
            spawnAt = Vec2(p.at.x.coerceIn(0f, size.widthMm), p.at.y.coerceIn(0f, size.heightMm)),
            spawnDepthMm = p.depthMm.coerceIn(0f, size.depthMm),
        )
    },
)

/**
 * A lagoon as it is written to storage: the scene, and the format's version.
 * Reading is forgiving: a species or decoration this version does not know
 * (written by a newer one) is left out rather than losing the whole lagoon,
 * and a file that cannot be read at all gives null, never a crash.
 */
@Serializable
data class SavedLagoon(val version: Int = VERSION, val scene: TankScene) {
    companion object {
        const val VERSION = 1
        /** A lagoon's sides: a screen's own at least, several tables of screens at most. */
        private const val MIN_SIDE_MM = 80f
        private const val MAX_SIDE_MM = 4000f
        private const val MIN_DEPTH_MM = 20f
        private const val MAX_DEPTH_MM = 300f
        /** Drawings unpacked at most while reading one lagoon (each is inflated and hashed). */
        private const val MAX_SKIN_CHECKS = 4 * TankScene.MAX_SKINS

        private val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

        fun encode(scene: TankScene): String = json.encodeToString(serializer(), SavedLagoon(VERSION, scene.withoutUnusedSkins()))

        fun decode(text: String): TankScene? {
            val saved = try {
                json.decodeFromString(serializer(), text)
            } catch (e: Exception) {
                // Malformed JSON, or values the model refuses (a negative size): nothing to restore.
                return null
            }
            if (saved.version > VERSION || saved.version < 1) return null
            val s = saved.scene
            // The numbers too come from a file, or another device: a tank of a sane size, and
            // everything in it inside it and of its kind's size.
            val size = TankSize(
                s.size.widthMm.coerceIn(MIN_SIDE_MM, MAX_SIDE_MM),
                s.size.heightMm.coerceIn(MIN_SIDE_MM, MAX_SIDE_MM),
                s.size.depthMm.coerceIn(MIN_DEPTH_MM, MAX_DEPTH_MM),
            )
            fun inside(p: Vec2) = Vec2(p.x.coerceIn(0f, size.widthMm), p.y.coerceIn(0f, size.heightMm))
            val known = s.creatures.filter { SpeciesCatalog[it.speciesId] != null }.distinctBy { it.id }.take(TankScene.MAX_CREATURES)
            // A drawing that does not match its id (damaged) is dropped, and the fish that wore it. Only the
            // drawings worn are looked at, the first intact copy of each, and only so many: each is unpacked.
            val worn = known.mapNotNullTo(HashSet()) { it.skin }
            var checks = MAX_SKIN_CHECKS
            val skins = s.skins.filter { it.id in worn }.groupBy { it.id }.values
                .mapNotNull { copies -> copies.firstOrNull { checks-- > 0 && it.isIntact } }
                .take(TankScene.MAX_SKINS)
            val skinIds = skins.mapTo(HashSet()) { it.id }
            val creatures = known.filter { it.skin == null || it.skin in skinIds }.map { c ->
                val range = SpeciesCatalog.require(c.speciesId).lengthMm
                c.copy(
                    lengthMm = c.lengthMm.coerceIn(range.start, range.endInclusive),
                    spawnAt = inside(c.spawnAt),
                    spawnDepthMm = c.spawnDepthMm.coerceIn(0f, size.depthMm),
                )
            }
            val decor = s.decor.filter { DecorCatalog[it.kindId] != null }.distinctBy { it.id }.take(TankScene.MAX_DECOR)
                .map { it.copy(at = inside(it.at)) }
            return s.copy(size = size, creatures = creatures, decor = decor, skins = skins).withoutUnusedSkins()
        }
    }
}
