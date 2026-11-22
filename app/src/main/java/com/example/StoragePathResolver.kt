package com.example

import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import java.io.File

/**
 * StoragePathResolver safely translates Android Storage Access Framework (SAF)
 * document tree URIs into real canonical filesystem paths for the VSCodium Node.js server.
 *
 * Rules:
 * - Accepts only authority "com.android.externalstorage.documents"
 * - "primary:rel" -> Environment.getExternalStorageDirectory()/rel
 * - "XXXX-XXXX:rel" -> /storage/XXXX-XXXX/rel
 * - Canonicalize and enforce strict path traversal containment under the designated volume root
 * - Validates existence, directory status, and read permissions
 */
object StoragePathResolver {
    const val EXTERNAL_STORAGE_AUTHORITY = "com.android.externalstorage.documents"
    private val SD_CARD_REGEX = Regex("^[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}$")

    fun resolveTreeUriToPath(uri: Uri): String? {
        if (uri.authority != EXTERNAL_STORAGE_AUTHORITY) {
            return null
        }

        val docId = try {
            if (DocumentsContract.isTreeUri(uri)) {
                DocumentsContract.getTreeDocumentId(uri)
            } else {
                DocumentsContract.getDocumentId(uri)
            }
        } catch (_: Exception) {
            return null
        } ?: return null

        return resolveDocumentIdToPath(docId)
    }

    internal fun resolveDocumentIdToPath(
        docId: String,
        primaryRootOverride: File? = null,
        storageRootOverride: File? = null
    ): String? {
        val colonIndex = docId.indexOf(':')
        if (colonIndex == -1) return null

        val type = docId.substring(0, colonIndex)
        val relPath = docId.substring(colonIndex + 1).trimStart('/')

        val (volumeRoot, candidateFile) = when {
            type.equals("primary", ignoreCase = true) -> {
                val root = primaryRootOverride ?: Environment.getExternalStorageDirectory()
                val candidate = if (relPath.isEmpty()) root else File(root, relPath)
                Pair(root, candidate)
            }
            SD_CARD_REGEX.matches(type) -> {
                val root = if (storageRootOverride != null) File(storageRootOverride, type) else File("/storage/$type")
                val candidate = if (relPath.isEmpty()) root else File(root, relPath)
                Pair(root, candidate)
            }
            else -> return null
        }

        return try {
            val canonicalRoot = volumeRoot.canonicalFile
            val canonicalCandidate = candidateFile.canonicalFile

            // Enforce path traversal containment under the root
            val rootPath = canonicalRoot.path
            val candidatePath = canonicalCandidate.path

            val isContained = candidatePath == rootPath ||
                candidatePath.startsWith(if (rootPath.endsWith(File.separator)) rootPath else rootPath + File.separator)

            if (!isContained) {
                return null
            }

            if (canonicalCandidate.exists() && canonicalCandidate.isDirectory && canonicalCandidate.canRead()) {
                canonicalCandidate.absolutePath
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }
}
