package io.ymusic.download

/**
 * The built-in download destination: the phone's public `Download/yt-music` folder. Android publishes
 * into it through MediaStore on API 29+ and the legacy public Downloads directory on 24–28, so it needs
 * no user-picked SAF folder — a picked folder still wins when one is set. Other platforms never set it
 * (they have no public Downloads dir), so a download there always needs a picked folder.
 *
 * The [URI] is a sentinel, not a real scheme: the storage publishes it itself instead of resolving it.
 */
object DefaultDownloadDestination {

    /** What the shell hands [io.ymusic.download.DownloadService.downloadFolder] when none is set. */
    const val URI: String = "mediastore://downloads/yt-music"

    /** The folder as the user sees it (`Download/yt-music` in the Files app). */
    const val DISPLAY_NAME: String = "Download/yt-music"

    /** MediaStore's `RELATIVE_PATH` (a trailing slash is required) — the same path as [DISPLAY_NAME]. */
    const val RELATIVE_PATH: String = "$DISPLAY_NAME/"

    /** The subfolder inside the public Downloads directory, for the legacy (API 24–28) path. */
    const val DIRECTORY_NAME: String = "yt-music"

    /** True for the sentinel [uri] — the caller must publish it itself; no folder resolves it. */
    fun isDefault(uri: String?): Boolean = uri == URI
}
