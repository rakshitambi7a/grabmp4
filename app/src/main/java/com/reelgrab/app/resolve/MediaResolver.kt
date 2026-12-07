package com.reelgrab.app.resolve

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout

sealed interface MediaResolveOutcome {
    data class Success(
        val media: ResolvedMedia,
        val extractorUsed: String,
    ) : MediaResolveOutcome

    data class Failure(
        val reason: ResolveFailure,
        val attemptSummaries: List<String>,
    ) : MediaResolveOutcome
}

/**
 * Orchestrates platform-matched extractors sequentially with per-extractor timeouts
 * and prioritized failure aggregation.
 */
class MediaResolver(
    private val extractors: List<MediaExtractor>,
    private val extractorTimeoutMs: Long = 15_000L,
) {
    suspend fun resolve(request: ExtractRequest, redirectDepth: Int = 0): MediaResolveOutcome {
        val matching = extractors.filter { request.platform in it.supportedPlatforms }
        if (matching.isEmpty()) {
            return MediaResolveOutcome.Failure(
                reason = ResolveFailure.ExtractorError("No extractor registered for ${request.platform.displayName}."),
                attemptSummaries = emptyList(),
            )
        }

        val failures = mutableListOf<ExtractResult.Failure>()
        val summaries = mutableListOf<String>()

        for (extractor in matching) {
            val result = try {
                withTimeout(extractorTimeoutMs) {
                    extractor.extract(request)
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
                    return MediaResolveOutcome.Success(result.media, extractor.name)
                }
                is ExtractResult.Redirect -> {
                    if (redirectDepth >= 1) {
                        failures += ExtractResult.Failure(
                            ResolveFailure.ExtractorError("Nested cross-platform redirect limit exceeded."),
                            extractor.name,
                        )
                    } else {
                        val t = result.target
                        return resolve(
                            ExtractRequest(
                                platform = t.platform,
                                mediaId = t.mediaId,
                                canonicalUrl = t.canonicalUrl,
                                preferGif = t.preferGif,
                                extraHint = t.extraHint,
                            ),
                            redirectDepth = redirectDepth + 1,
                        )
                    }
                }
                is ExtractResult.Failure -> {
                    failures += result
                    summaries += "${result.extractorName}: ${describeFailure(result.failure)}"
                    if (result.failure is ResolveFailure.NetworkOffline) {
                        return MediaResolveOutcome.Failure(result.failure, summaries)
                    }
                }
            }
        }

        val prioritized = pickBestFailure(failures.map { it.failure })
        return MediaResolveOutcome.Failure(prioritized, summaries)
    }

    private fun pickBestFailure(failures: List<ResolveFailure>): ResolveFailure {
        return failures.firstOrNull { it is ResolveFailure.NetworkOffline }
            ?: failures.firstOrNull { it is ResolveFailure.DeletedOrPrivate }
            ?: failures.firstOrNull { it is ResolveFailure.RateLimited }
            ?: failures.firstOrNull { it is ResolveFailure.NoVideoFound }
            ?: ResolveFailure.ExtractorError("All extractors failed to resolve media.")
    }

    private fun describeFailure(failure: ResolveFailure): String = when (failure) {
        is ResolveFailure.DeletedOrPrivate -> failure.detail
        is ResolveFailure.RateLimited -> failure.detail
        is ResolveFailure.NetworkOffline -> failure.detail
        is ResolveFailure.NoVideoFound -> failure.detail
        is ResolveFailure.ExtractorError -> failure.detail
    }
}
