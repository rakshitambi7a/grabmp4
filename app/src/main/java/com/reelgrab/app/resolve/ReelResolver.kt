package com.reelgrab.app.resolve

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout

sealed interface ReelResolveOutcome {
    data class Success(
        val media: ResolvedMedia,
        val extractorUsed: String,
    ) : ReelResolveOutcome

    data class Failure(
        val reason: ResolveFailure,
        val attemptSummaries: List<String>,
    ) : ReelResolveOutcome
}

/**
 * Orchestrates the pluggable extractor chain in priority order with per-extractor timeouts
 * and clean failure aggregation.
 */
class ReelResolver(
    private val extractors: List<ReelExtractor>,
    private val extractorTimeoutMs: Long = 15_000L,
) {
    suspend fun resolve(shortcode: String, canonicalUrl: String): ReelResolveOutcome {
        val failures = mutableListOf<ExtractResult.Failure>()
        val summaries = mutableListOf<String>()

        for (extractor in extractors) {
            val result = try {
                withTimeout(extractorTimeoutMs) {
                    extractor.extract(shortcode, canonicalUrl)
                }
            } catch (_: TimeoutCancellationException) {
                ExtractResult.Failure(
                    ResolveFailure.ExtractorError("Timed out after ${extractorTimeoutMs}ms."),
                    extractor.name,
                )
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                ExtractResult.Failure(
                    ResolveFailure.ExtractorError("${t.javaClass.simpleName}: ${t.message}"),
                    extractor.name,
                )
            }

            when (result) {
                is ExtractResult.Success -> {
                    return ReelResolveOutcome.Success(result.media, extractor.name)
                }
                is ExtractResult.Failure -> {
                    failures += result
                    summaries += "${result.extractorName}: ${describeFailure(result.failure)}"
                    if (result.failure is ResolveFailure.NetworkOffline) {
                        // Do not waste cycles probing remaining extractors when device is offline
                        return ReelResolveOutcome.Failure(result.failure, summaries)
                    }
                }
            }
        }

        val prioritized = pickBestFailure(failures.map { it.failure })
        return ReelResolveOutcome.Failure(prioritized, summaries)
    }

    private fun pickBestFailure(failures: List<ResolveFailure>): ResolveFailure {
        return failures.firstOrNull { it is ResolveFailure.NetworkOffline }
            ?: failures.firstOrNull { it is ResolveFailure.DeletedOrPrivate }
            ?: failures.firstOrNull { it is ResolveFailure.RateLimited }
            ?: failures.firstOrNull { it is ResolveFailure.NoVideoFound }
            ?: ResolveFailure.ExtractorError(
                "All extractors failed to resolve media."
            )
    }

    private fun describeFailure(failure: ResolveFailure): String = when (failure) {
        is ResolveFailure.DeletedOrPrivate -> failure.detail
        is ResolveFailure.RateLimited -> failure.detail
        is ResolveFailure.NetworkOffline -> failure.detail
        is ResolveFailure.NoVideoFound -> failure.detail
        is ResolveFailure.ExtractorError -> failure.detail
    }
}
