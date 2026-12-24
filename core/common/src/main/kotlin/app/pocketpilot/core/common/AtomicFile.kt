package app.pocketpilot.core.common

import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Writes [text] to [file] through a temporary file in the same folder, then replaces [file] in one step. The old file
 * is never deleted first, so a failed write keeps it. The text is synced to disk before the move, so a power cut cannot
 * leave an empty file in its place, and each write has its own temporary file, so writers at the same time do not mix.
 * The plain move is only for a file system without atomic moves.
 */
fun writeAtomically(
    file: File,
    text: String,
) {
    val folder = file.absoluteFile.parentFile
    folder.mkdirs()
    val temp = File.createTempFile("${file.name}.", ".tmp", folder)
    try {
        FileOutputStream(temp).use { out ->
            out.write(text.toByteArray())
            out.fd.sync()
        }
        try {
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    } finally {
        temp.delete()
    }
}
