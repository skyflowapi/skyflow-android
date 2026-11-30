package Skyflow.core.file

import Skyflow.LogLevel
import Skyflow.SkyflowErrorCode
import Skyflow.SkyflowInternalError

/**
 * Client-side file validation shared by both SDKs. Pure and contract-agnostic: it works on
 * primitives + [SelectedFile] (no skyvault/flowvault types), so it lives in `common/` and can be
 * reused when flowvault adopts file upload.
 *
 * Every check throws [SkyflowInternalError] (which is the product's `SkyflowError`) so the failure
 * flows into the caller's `onFailure` with no network request — the "fail fast" contract from the
 * design doc. The server enforces these too; this is the first, friendlier line of defence.
 */
internal object FileUploadValidator {

    /**
     * Server-fixed cap for a single [Skyflow.FileElementType.FILE_INPUT], and the default per-file
     * cap for a multi-file element. 32 MB decimal, matching skyflow-js (`maxFileSize` default
     * `32_000_000`).
     */
    const val SINGLE_FILE_MAX_BYTES: Long = 32_000_000L

    /** Default max files for a multi-file element when [maxFileCount] is not set. */
    const val DEFAULT_MAX_FILE_COUNT: Int = 4

    // Dangerous/unsupported types, blocked regardless of allowedFileType. Keeps parity with JS and
    // adds .apk for Android.
    private val BLOCKED_EXTENSIONS = setOf("zip", "exe", "rar", "deb", "apk")

    // File-name character rule (JS set): alphanumerics and ! - _ . * ( ). Any other character is
    // replaced with '_' by [sanitizeFileName] — we clean names, never reject a file for its name.
    private val UNSAFE_NAME_CHARS = Regex("[^A-Za-z0-9!\\-_.*()]")

    /**
     * Clean a file name for upload: trim it and replace every character outside the allowed set with
     * `_`, keeping the dot(s) and extension; a blank name falls back to `file`. Applied on the
     * `preserveFileName = true` upload path as a final trim/safeguard — invalid names are already
     * rejected up front by [isValidFileName] (parity with skyflow-js / the iOS SDK).
     */
    fun sanitizeFileName(name: String): String {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return "file"
        return trimmed.replace(UNSAFE_NAME_CHARS, "_")
    }

    /**
     * Whether [name] is a valid upload name when `preserveFileName` is on: non-empty after trimming
     * and containing only alphanumerics and ! - _ . * ( ). Mirrors skyflow-js ALLOWED_NAME_FOR_FILE
     * and the iOS SDK's file-name rule.
     */
    fun isValidFileName(name: String): Boolean {
        val trimmed = name.trim()
        return trimmed.isNotEmpty() && !UNSAFE_NAME_CHARS.containsMatchIn(trimmed)
    }

    /**
     * Validate the number of files picked for one element.
     *
     * @param count       how many files are currently selected.
     * @param required    whether at least one file must be selected.
     * @param maxCount    the effective max (already defaulted by the caller for multi-file).
     */
    fun validateCount(
        count: Int,
        required: Boolean,
        maxCount: Int,
        column: String?,
        tag: String?,
        logLevel: LogLevel,
    ) {
        if (count == 0) {
            if (required) {
                throw SkyflowInternalError(
                    SkyflowErrorCode.FILE_NOT_SELECTED, tag, logLevel, arrayOf(column ?: "")
                )
            }
            return
        }
        if (count > maxCount) {
            throw SkyflowInternalError(
                SkyflowErrorCode.FILE_COUNT_EXCEEDED, tag, logLevel, arrayOf(column ?: "")
            )
        }
    }

    /**
     * Validate a single picked file: type, emptiness, size, and — when [preserveFileName] is on —
     * the file name. With `preserveFileName = true` the original name is uploaded, so a name with
     * characters outside the allowed set (alphanumerics and ! - _ . * ( )) is rejected, matching
     * skyflow-js and the iOS SDK. With `preserveFileName = false` a generated name is uploaded, so
     * the name is not checked.
     *
     * @param maxFileSizeBytes  effective per-file cap in bytes.
     * @param preserveFileName  whether the original name is kept (and therefore validated).
     */
    fun validateFile(
        file: SelectedFile,
        allowedFileType: Array<String>?,
        blockEmptyFiles: Boolean,
        maxFileSizeBytes: Long,
        tag: String?,
        logLevel: LogLevel,
        preserveFileName: Boolean = false,
    ) {
        val ext = file.extension

        if (BLOCKED_EXTENSIONS.contains(ext)) {
            throw SkyflowInternalError(
                SkyflowErrorCode.FILE_TYPE_NOT_ALLOWED, tag, logLevel, arrayOf(file.name)
            )
        }

        if (!allowedFileType.isNullOrEmpty() && !matchesAllowedType(file, allowedFileType)) {
            throw SkyflowInternalError(
                SkyflowErrorCode.FILE_TYPE_NOT_ALLOWED, tag, logLevel, arrayOf(file.name)
            )
        }

        if (blockEmptyFiles && file.sizeBytes == 0L) {
            throw SkyflowInternalError(
                SkyflowErrorCode.EMPTY_FILE, tag, logLevel, arrayOf(file.name)
            )
        }

        if (file.sizeBytes > maxFileSizeBytes) {
            throw SkyflowInternalError(
                SkyflowErrorCode.FILE_SIZE_EXCEEDED, tag, logLevel, arrayOf(file.name)
            )
        }

        // With preserveFileName the original name is uploaded, so it must match the allowed-name set
        // (reject rather than silently clean) — parity with skyflow-js and the iOS SDK.
        if (preserveFileName && !isValidFileName(file.name)) {
            throw SkyflowInternalError(
                SkyflowErrorCode.INVALID_FILE_NAME, tag, logLevel, arrayOf(file.name)
            )
        }
    }

    /**
     * Whether [file] matches any entry in [allowedFileType]. Each entry is a file extension
     * (`".pdf"` or `"pdf"`), an exact MIME type (`"application/pdf"`) or a MIME wildcard
     * (an `image/` prefix ending in `*`) — the same cross-SDK contract, not extension-only.
     * Extension entries are matched against the file's extension; MIME and wildcard entries against
     * its resolved content type ([SelectedFile.mimeType], which the picker fills from the extension
     * when the provider omits it). A null/unresolved MIME simply can't satisfy a MIME/wildcard entry.
     */
    private fun matchesAllowedType(file: SelectedFile, allowedFileType: Array<String>): Boolean {
        val ext = file.extension
        val mime = file.mimeType?.trim()?.lowercase()
        return allowedFileType.any { raw ->
            val entry = raw.trim().lowercase()
            when {
                entry.isEmpty() -> false
                entry.endsWith("/*") -> mime != null && mime.startsWith(entry.dropLast(1))
                entry.contains('/') -> mime == entry
                else -> ext.isNotEmpty() && ext == entry.trimStart('.')
            }
        }
    }
}
