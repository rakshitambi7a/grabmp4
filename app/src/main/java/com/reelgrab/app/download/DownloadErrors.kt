package com.reelgrab.app.download

sealed class DownloadStageException(message: String, cause: Throwable? = null) : Exception(message, cause)

class NetworkOfflineException(message: String, cause: Throwable? = null) : DownloadStageException(message, cause)
class RateLimitedException(message: String, cause: Throwable? = null) : DownloadStageException(message, cause)
class NoStorageSpaceException(message: String, cause: Throwable? = null) : DownloadStageException(message, cause)
class ChunkVerificationException(message: String, cause: Throwable? = null) : DownloadStageException(message, cause)
class MuxException(message: String, cause: Throwable? = null) : DownloadStageException(message, cause)
