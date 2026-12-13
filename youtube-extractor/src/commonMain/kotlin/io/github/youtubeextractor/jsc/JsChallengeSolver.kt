package io.github.youtubeextractor.jsc

internal data class ChallengeSolveResult(
    val nSolutions: Map<String, String>,
    val sigSolutions: Map<String, String>,
)

internal interface JsChallengeSolver {
    suspend fun solve(
        playerUrl: String,
        loadPlayerCode: suspend () -> String,
        nChallenges: Collection<String>,
        sigChallenges: Collection<String>,
    ): ChallengeSolveResult

    fun close()
}
