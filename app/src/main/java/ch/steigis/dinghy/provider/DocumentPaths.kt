package ch.steigis.dinghy.provider

import ch.steigis.dinghy.engine.isSameOrInside
import java.io.File
import java.io.FileNotFoundException

/*
 * Checks on paths and names that come from other apps.
 *
 * An app that was granted one directory builds document IDs itself, and the
 * system only asks isChildDocument whether each one is below its grant. That is
 * a comparison of text, so "granted/../../elsewhere" has to be refused before
 * it is compared, or the grant would reach every file Dinghy can.
 */

/** Whether [path] stays below where it starts, going by its text alone. */
internal fun isPlainPath(path: String): Boolean =
    '\u0000' !in path && path.split('/').none { it == "." || it == ".." }

/** Returns [name] if it names one file in a directory, and throws otherwise. */
internal fun requirePlainName(name: String): String {
    if (name.isEmpty() || '/' in name || !isPlainPath(name)) {
        throw FileNotFoundException("not a usable file name: $name")
    }
    return name
}

/**
 * The file at [path] below [root]. Resolved, so that a symbolic link in the
 * folder cannot lead out of it either.
 */
internal fun fileInside(root: String, path: String): File {
    val file = if (path.isEmpty()) File(root) else File(root, path)
    if (!isPlainPath(path) || !isSameOrInside(file.canonicalPath, File(root).canonicalPath)) {
        throw FileNotFoundException("$path is outside its folder")
    }
    return file
}

/**
 * Whether [path] is Syncthing's own bookkeeping in a folder's root. Changing
 * it would change what the folder syncs. Compared without case because shared
 * storage ignores case.
 */
internal fun isSyncthingInternal(path: String): Boolean =
    path.trimStart('/').substringBefore('/').lowercase() in
        setOf(".stfolder", ".stignore", ".stversions")
