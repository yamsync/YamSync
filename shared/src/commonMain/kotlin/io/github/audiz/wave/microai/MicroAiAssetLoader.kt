package io.github.audiz.wave.microai

import io.github.audiz.DispatcherIO
import io.github.audiz.readBinaryFile
import io.github.audiz.readTextFile
import io.github.audiz.util.AppLogger
import io.github.audiz.writeBinaryFileAtomic
import io.github.audiz.writeTextFileAtomic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
internal data class MicroAiOtaManifest(
    val version: Int = 0,
    val basisEpoch: Int = 0,
    val artistVectorsSha256: String = "",
    val seedCatalogSha256: String = "",
)

internal data class LoadedMicroAiAssets(
    val vectorMap: ArtistVectorMap,
    val seedCatalog: SeedCatalog?,
    val vectorsFromOta: Boolean,
    val catalogFromOta: Boolean,
)

// Loads OTA `artist_vectors.bin` / `seed_catalog.bin` with SHA-256 + basis_epoch validation
// and automatic rollback to bundled resources on any corruption or epoch mismatch.
internal class MicroAiAssetLoader(
    private val getMusicStoragePath: () -> String,
    private val readBytes: (String) -> ByteArray? = ::readBinaryFile,
    private val writeBytes: (String, ByteArray) -> Boolean = ::writeBinaryFileAtomic,
    private val readText: (String) -> String? = ::readTextFile,
    private val writeText: (String, String) -> Boolean = ::writeTextFileAtomic,
    private val loadBundledVectors: suspend () -> ArtistVectorMap = ::loadBundledArtistVectorMap,
    private val loadBundledCatalog: suspend () -> SeedCatalog = ::loadBundledSeedCatalog,
) {
    suspend fun loadAssets(): LoadedMicroAiAssets = withContext(DispatcherIO) {
        val basePath = getMusicStoragePath().trim()
        val manifest = if (basePath.isNotBlank()) readManifest(basePath) else null

        var vectorMap: ArtistVectorMap? = null
        var vectorsFromOta = false
        if (basePath.isNotBlank() && manifest != null && manifest.artistVectorsSha256.isNotBlank()) {
            val otaBytes = readBytes(otaVectorsPath(basePath))
            if (otaBytes != null) {
                try {
                    val actualHash = Sha256.hex(otaBytes)
                    require(actualHash.equals(manifest.artistVectorsSha256, ignoreCase = true)) {
                        "SHA-256 mismatch for OTA artist_vectors.bin"
                    }
                    val parsed = ArtistVectorMap.parse(otaBytes)
                    require(manifest.basisEpoch <= 0 || parsed.basisEpoch == manifest.basisEpoch) {
                        "basis_epoch mismatch: parsed=${parsed.basisEpoch}, manifest=${manifest.basisEpoch}"
                    }
                    vectorMap = parsed
                    vectorsFromOta = true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    AppLogger.w(TAG, "OTA artist_vectors.bin повреждён, откат на встроенный: ${e.message}")
                }
            }
        }
        val finalMap = vectorMap ?: loadBundledVectors()

        var seedCatalog: SeedCatalog? = null
        var catalogFromOta = false
        if (basePath.isNotBlank() && manifest != null && manifest.seedCatalogSha256.isNotBlank()) {
            val otaBytes = readBytes(otaCatalogPath(basePath))
            if (otaBytes != null) {
                try {
                    val actualHash = Sha256.hex(otaBytes)
                    require(actualHash.equals(manifest.seedCatalogSha256, ignoreCase = true)) {
                        "SHA-256 mismatch for OTA seed_catalog.bin"
                    }
                    val parsed = SeedCatalog.parse(otaBytes)
                    require(
                        parsed.basisEpoch == finalMap.basisEpoch &&
                            parsed.artistCount == finalMap.artistCount
                    ) {
                        "OTA seed_catalog epoch/artistCount mismatch vs active vector map"
                    }
                    seedCatalog = parsed
                    catalogFromOta = true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    AppLogger.w(TAG, "OTA seed_catalog.bin повреждён, откат на встроенный: ${e.message}")
                }
            }
        }
        if (seedCatalog == null) {
            seedCatalog = try {
                val bundled = loadBundledCatalog()
                if (bundled.basisEpoch == finalMap.basisEpoch && bundled.artistCount == finalMap.artistCount) {
                    bundled
                } else {
                    AppLogger.w(
                        TAG,
                        "Встроенный seed_catalog.bin (epoch=${bundled.basisEpoch}, S=${bundled.artistCount}) " +
                            "не совместим с картой (epoch=${finalMap.basisEpoch}, S=${finalMap.artistCount})",
                    )
                    null
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLogger.w(TAG, "Не удалось загрузить встроенный seed_catalog.bin: ${e.message}")
                null
            }
        }

        LoadedMicroAiAssets(
            vectorMap = finalMap,
            seedCatalog = seedCatalog,
            vectorsFromOta = vectorsFromOta,
            catalogFromOta = catalogFromOta,
        )
    }

    /**
     * Validates bytes + SHA-256 + epoch compatibility in memory before atomically writing OTA files.
     */
    suspend fun installOtaBundle(
        vectorsBytes: ByteArray,
        expectedVectorsSha256: String,
        catalogBytes: ByteArray? = null,
        expectedCatalogSha256: String = "",
    ): Result<LoadedMicroAiAssets> = withContext(DispatcherIO) {
        try {
            val basePath = getMusicStoragePath().trim()
            require(basePath.isNotBlank()) { "Music storage path is blank" }
            val vecHash = Sha256.hex(vectorsBytes)
            require(vecHash.equals(expectedVectorsSha256, ignoreCase = true)) {
                "Vectors SHA-256 mismatch"
            }
            val parsedMap = ArtistVectorMap.parse(vectorsBytes)

            var parsedCatalog: SeedCatalog? = null
            var catHash = ""
            if (catalogBytes != null) {
                catHash = Sha256.hex(catalogBytes)
                require(expectedCatalogSha256.isBlank() || catHash.equals(expectedCatalogSha256, ignoreCase = true)) {
                    "SeedCatalog SHA-256 mismatch"
                }
                val cat = SeedCatalog.parse(catalogBytes)
                require(cat.basisEpoch == parsedMap.basisEpoch && cat.artistCount == parsedMap.artistCount) {
                    "SeedCatalog does not match ArtistVectorMap epoch/artistCount"
                }
                parsedCatalog = cat
            }

            require(writeBytes(otaVectorsPath(basePath), vectorsBytes)) { "Atomic write failed for artist_vectors.bin" }
            if (catalogBytes != null) {
                require(writeBytes(otaCatalogPath(basePath), catalogBytes)) { "Atomic write failed for seed_catalog.bin" }
            }
            val manifest = MicroAiOtaManifest(
                version = parsedMap.version,
                basisEpoch = parsedMap.basisEpoch,
                artistVectorsSha256 = vecHash,
                seedCatalogSha256 = catHash,
            )
            require(writeText(otaManifestPath(basePath), json.encodeToString(MicroAiOtaManifest.serializer(), manifest))) {
                "Atomic write failed for ota_manifest.json"
            }
            Result.success(
                LoadedMicroAiAssets(
                    vectorMap = parsedMap,
                    seedCatalog = parsedCatalog,
                    vectorsFromOta = true,
                    catalogFromOta = parsedCatalog != null,
                )
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(e)
        }
    }

    private fun readManifest(basePath: String): MicroAiOtaManifest? {
        val raw = readText(otaManifestPath(basePath))?.trim().orEmpty()
        if (raw.isEmpty()) return null
        return try {
            json.decodeFromString(MicroAiOtaManifest.serializer(), raw)
        } catch (_: Throwable) {
            null
        }
    }

    companion object {
        private const val TAG = "MicroAiAssetLoader"
        private val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

        internal fun otaDir(musicStoragePath: String): String =
            "${musicStoragePath.trimEnd('/', '\\')}/playlists/microai_ota"

        internal fun otaManifestPath(musicStoragePath: String): String = "${otaDir(musicStoragePath)}/ota_manifest.json"
        internal fun otaVectorsPath(musicStoragePath: String): String = "${otaDir(musicStoragePath)}/artist_vectors.bin"
        internal fun otaCatalogPath(musicStoragePath: String): String = "${otaDir(musicStoragePath)}/seed_catalog.bin"
    }
}
