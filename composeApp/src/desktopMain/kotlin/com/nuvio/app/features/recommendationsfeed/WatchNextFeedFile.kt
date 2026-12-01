package com.nuvio.app.features.recommendationsfeed

import kotlinx.serialization.encodeToString
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

/*
 * The drop-directory writer (spec §1.1): one file per producer, `<slug>.json`, written ATOMICALLY —
 * a complete temp file in the same directory, then rename(2) over the target — so a consumer
 * watching the directory (KDirWatch/inotify) can never observe a partial document. Dotfiles and
 * `*.tmp*` names are invisible to consumers per the spec; the temp name honours both.
 */

internal object WatchNextFeedFile {
    /** `~/.local/state/watch-next/` — XDG state dir (§1.1), overridable for tests. */
    fun defaultDirectory(userHome: Path = Path.of(System.getProperty("user.home"))): Path {
        val stateHome = System.getenv("XDG_STATE_HOME")?.takeIf { it.isNotBlank() }
            ?.let { Path.of(it) }
            ?: userHome.resolve(".local").resolve("state")
        return stateHome.resolve("watch-next")
    }

    fun publish(document: WatchNextFeedDocument, directory: Path, slug: String = "nuvio"): Path {
        Files.createDirectories(directory)
        val target = directory.resolve("$slug.json")
        val temp = directory.resolve(".$slug.$${ProcessHandle.current().pid()}.tmp")
        try {
            Files.newBufferedWriter(
                temp,
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE,
            ).use { writer ->
                writer.write(WatchNextFeedJson.encodeToString(document))
                writer.flush()
            }
            // Same-directory rename is atomic on Linux; the consumer either sees the old file or
            // the complete new one, never a partial write.
            return Files.move(
                temp,
                target,
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } finally {
            Files.deleteIfExists(temp)
        }
    }
}
