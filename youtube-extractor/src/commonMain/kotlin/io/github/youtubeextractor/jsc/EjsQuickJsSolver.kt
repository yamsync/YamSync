package io.github.youtubeextractor.jsc

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.function
import io.github.youtubeextractor.api.EjsScriptBundle
import io.github.youtubeextractor.api.YouTubeExtractionException
import io.github.youtubeextractor.api.YouTubeLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

internal class EjsQuickJsSolver(
    private val scriptProvider: (suspend () -> EjsScriptBundle?)? = null,
    private val logger: YouTubeLogger? = null,
) : JsChallengeSolver {

    private val mutex = Mutex()
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private var runtime: QuickJs? = null
    private var pendingInputJson: String = ""

    private val preprocessedPlayers = LinkedHashMap<String, String>()
    private val nCache = LinkedHashMap<Pair<String, String>, String>()
    private val sigCache = LinkedHashMap<Pair<String, String>, String>()

    override suspend fun solve(
        playerUrl: String,
        loadPlayerCode: suspend () -> String,
        nChallenges: Collection<String>,
        sigChallenges: Collection<String>,
    ): ChallengeSolveResult {
        val uniqueN = nChallenges.filter { it.isNotEmpty() }.distinct()
        val uniqueSig = sigChallenges.filter { it.isNotEmpty() }.distinct()
        if (uniqueN.isEmpty() && uniqueSig.isEmpty()) {
            return ChallengeSolveResult(emptyMap(), emptyMap())
        }

        return mutex.withLock {
            val resolvedN = LinkedHashMap<String, String>()
            val missingN = mutableListOf<String>()
            for (n in uniqueN) {
                val cached = nCache[playerUrl to n]
                if (cached != null) resolvedN[n] = cached else missingN.add(n)
            }

            val resolvedSig = LinkedHashMap<String, String>()
            val missingSig = mutableListOf<String>()
            for (sig in uniqueSig) {
                val cached = sigCache[playerUrl to sig]
                if (cached != null) resolvedSig[sig] = cached else missingSig.add(sig)
            }

            if (missingN.isEmpty() && missingSig.isEmpty()) {
                return@withLock ChallengeSolveResult(resolvedN, resolvedSig)
            }

            val preprocessed = preprocessedPlayers[playerUrl]
            val rawPlayerCode = if (preprocessed == null) loadPlayerCode() else null

            val requestTypes = mutableListOf<String>()
            val requestsJson = buildJsonArray {
                if (missingN.isNotEmpty()) {
                    requestTypes.add("n")
                    add(buildJsonObject {
                        put("type", "n")
                        put("challenges", JsonArray(missingN.map { kotlinx.serialization.json.JsonPrimitive(it) }))
                    })
                }
                if (missingSig.isNotEmpty()) {
                    requestTypes.add("sig")
                    add(buildJsonObject {
                        put("type", "sig")
                        put("challenges", JsonArray(missingSig.map { kotlinx.serialization.json.JsonPrimitive(it) }))
                    })
                }
            }

            val inputPayload = buildJsonObject {
                if (preprocessed != null) {
                    put("type", "preprocessed")
                    put("preprocessed_player", preprocessed)
                } else {
                    put("type", "player")
                    put("player", rawPlayerCode.orEmpty())
                    put("output_preprocessed", true)
                }
                put("requests", requestsJson)
            }.toString()

            val outputText = withContext(Dispatchers.Default) {
                val qjs = ensureInitializedRuntime()
                try {
                    pendingInputJson = inputPayload
                    val res = qjs.evaluate<String>(
                        code = "JSON.stringify(jsc.default(JSON.parse(__ytEjsReadInput())))",
                        filename = "yt.solver.invoke.js",
                    )
                    qjs.gc()
                    res
                } catch (e: CancellationException) {
                    resetRuntime()
                    throw e
                } catch (e: Exception) {
                    resetRuntime()
                    throw YouTubeExtractionException("Ошибка выполнения JS-решателя: ${e.message}", e)
                } finally {
                    pendingInputJson = ""
                }
            }

            val root = runCatching { json.parseToJsonElement(outputText).jsonObject }
                .getOrElse { e ->
                    throw YouTubeExtractionException("Некорректный ответ JS-решателя: ${e.message}", e)
                }

            if (root["type"]?.jsonPrimitive?.contentOrNull == "error") {
                val err = root["error"]?.jsonPrimitive?.contentOrNull ?: "unknown error"
                throw YouTubeExtractionException("JS-решатель вернул ошибку: $err")
            }

            root["preprocessed_player"]?.jsonPrimitive?.contentOrNull
                ?.takeIf { it.isNotBlank() }
                ?.let { prepared ->
                    putBounded(preprocessedPlayers, playerUrl, prepared, MAX_PREPROCESSED_CACHE)
                }

            val responses = root["responses"]?.jsonArray.orEmpty()
            for ((idx, reqType) in requestTypes.withIndex()) {
                val respObj = responses.getOrNull(idx)?.jsonObject ?: continue
                if (respObj["type"]?.jsonPrimitive?.contentOrNull == "error") {
                    val err = respObj["error"]?.jsonPrimitive?.contentOrNull ?: "unknown"
                    logger?.log(YouTubeLogger.Level.WARN, TAG, "Задача '$reqType' не решена: $err")
                    continue
                }
                val dataObj: JsonObject = respObj["data"]?.jsonObject ?: continue
                for ((challenge, valueEl) in dataObj) {
                    val solved = valueEl.jsonPrimitive.contentOrNull ?: continue
                    if (reqType == "n") {
                        resolvedN[challenge] = solved
                        putBounded(nCache, playerUrl to challenge, solved, MAX_CHALLENGE_CACHE)
                    } else if (reqType == "sig") {
                        resolvedSig[challenge] = solved
                        putBounded(sigCache, playerUrl to challenge, solved, MAX_CHALLENGE_CACHE)
                    }
                }
            }

            ChallengeSolveResult(
                nSolutions = resolvedN,
                sigSolutions = resolvedSig,
            )
        }
    }

    private suspend fun ensureInitializedRuntime(): QuickJs {
        runtime?.takeIf { !it.isClosed }?.let { return it }

        val customBundle = runCatching { scriptProvider?.invoke() }.getOrNull()
        val libCode = customBundle?.libScript ?: EmbeddedEjsBundle.libScript
        val coreCode = customBundle?.coreScript ?: EmbeddedEjsBundle.coreScript

        val qjs = QuickJs.create(jobDispatcher = Dispatchers.Default).apply {
            // Large player scripts require a deeper stack and AST heap headroom in meriyah.
            maxStackSize = 16L * 1024L * 1024L
            memoryLimit = 512L * 1024L * 1024L
            evaluationTimeoutMillis = 60_000L
        }

        try {
            qjs.function<String>("__ytEjsReadInput") { pendingInputJson }
            qjs.evaluate<Any?>(libCode, filename = "yt.solver.lib.min.js")
            qjs.evaluate<Any?>(
                code = """
                    function require(name) {
                        var root = (typeof lib !== "undefined" && lib) ? (lib.lib || lib) : {};
                        var mod = root[name];
                        if (!mod) {
                            throw new Error("Missing library: " + name);
                        }
                        return mod;
                    }
                    if (typeof globalThis.structuredClone !== "function") {
                        globalThis.structuredClone = function(x) {
                            return JSON.parse(JSON.stringify(x));
                        };
                    }
                """.trimIndent(),
                filename = "yt.solver.shim.js",
            )
            qjs.evaluate<Any?>(coreCode, filename = "yt.solver.core.min.js")
            runtime = qjs
            logger?.log(YouTubeLogger.Level.DEBUG, TAG, "QuickJS EJS runtime initialized")
            return qjs
        } catch (e: CancellationException) {
            qjs.close()
            throw e
        } catch (e: Exception) {
            qjs.close()
            throw YouTubeExtractionException("Не удалось инициализировать QuickJS EJS: ${e.message}", e)
        }
    }

    private fun resetRuntime() {
        runCatching { runtime?.close() }
        runtime = null
    }

    override fun close() {
        resetRuntime()
    }

    private fun <K, V> putBounded(map: LinkedHashMap<K, V>, key: K, value: V, maxSize: Int) {
        if (map.size >= maxSize && !map.containsKey(key)) {
            val oldest = map.keys.firstOrNull()
            if (oldest != null) map.remove(oldest)
        }
        map[key] = value
    }

    private companion object {
        const val TAG = "EjsQuickJsSolver"
        const val MAX_PREPROCESSED_CACHE = 8
        const val MAX_CHALLENGE_CACHE = 256
    }
}
