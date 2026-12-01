package Skyflow.core.file

/**
 * Client-side file validation shared by both SDKs. Pure and contract-agnostic: it works on
 * primitives + [SelectedFile] (no skyvault/flowvault types), so it lives in `common/` and can be
 * reused when flowvault adopts file upload.
 *
 * [validate] returns a [FileValidationError] (or `null` when the selection is valid) rather than
 * throwing — the element shows its [FileValidationError.displayMessage] as soon as files are picked,
 * and `uploadFiles(...)` reports its [FileValidationError.reportMessage]. The order of checks matches
 * the other native SDK so both surface the same error for the same selection. The server enforces
 * these rules too; this is the first, friendlier line of defence.
 */
internal object FileUploadValidator {

    /**
     * Server-fixed cap for a single [Skyflow.FileElementType.FILE_INPUT], and the default per-file
     * cap for a multi-file element. 32 MB decimal (32_000_000 bytes).
     */
    const val SINGLE_FILE_MAX_BYTES: Long = 32_000_000L

    /** Default max files for a multi-file element when `maxFileCount` is not set. */
    const val DEFAULT_MAX_FILE_COUNT: Int = 4

    // Dangerous/unsupported types, blocked regardless of allowedFileType (.apk is Android-specific).
    private val BLOCKED_EXTENSIONS = setOf("zip", "exe", "rar", "deb", "apk")

    // File-name character rule: alphanumerics and ! - _ . * ( ). [isValidFileName] rejects a name
    // with any other character on the preserveFileName path; [sanitizeFileName] replaces them with '_'.
    private val UNSAFE_NAME_CHARS = Regex("[^A-Za-z0-9!\\-_.*()]")

    /**
     * Clean a file name for upload: trim it and replace every character outside the allowed set with
     * `_`, keeping the dot(s) and extension; a blank name falls back to `file`. Applied on the
     * `preserveFileName = true` upload path as a final trim/safeguard — invalid names are already
     * rejected up front by [isValidFileName].
     */
    fun sanitizeFileName(name: String): String {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return "file"
        return trimmed.replace(UNSAFE_NAME_CHARS, "_")
    }

    /**
     * Whether [name] is a valid upload name when `preserveFileName` is on: non-empty after trimming
     * and containing only alphanumerics and ! - _ . * ( ).
     */
    fun isValidFileName(name: String): Boolean {
        val trimmed = name.trim()
        return trimmed.isNotEmpty() && !UNSAFE_NAME_CHARS.containsMatchIn(trimmed)
    }

    /**
     * Validate one element's current selection. Returns the first [FileValidationError], or `null`
     * when every file passes.
     *
     * @param isMultiple        a multi-file element (honours [maxFileCount]); single otherwise.
     * @param required          at least one file must be selected.
     * @param maxFileSizeBytes  effective per-file cap in bytes.
     * @param maxFileCount      effective max file count (1 for a single element).
     * @param preserveFileName  when on, the original name is uploaded and so is validated.
     */
    fun validate(
        files: List<SelectedFile>,
        isMultiple: Boolean,
        required: Boolean,
        allowedFileType: Array<String>?,
        blockEmptyFiles: Boolean,
        preserveFileName: Boolean,
        maxFileSizeBytes: Long,
        maxFileCount: Int,
    ): FileValidationError? {
        if (files.isEmpty()) {
            return if (required) FileValidationError.NoFileSelected else null
        }
        return if (isMultiple)
            validateMultiple(files, allowedFileType, blockEmptyFiles, preserveFileName, maxFileSizeBytes, maxFileCount)
        else
            validateSingle(files[0], allowedFileType, blockEmptyFiles, preserveFileName, maxFileSizeBytes)
    }

    private fun validateSingle(
        file: SelectedFile,
        allowedFileType: Array<String>?,
        blockEmptyFiles: Boolean,
        preserveFileName: Boolean,
        maxFileSizeBytes: Long,
    ): FileValidationError? {
        contentError(file, allowedFileType, blockEmptyFiles)?.let { return it }
        if (file.sizeBytes > maxFileSizeBytes) return FileValidationError.InvalidFileSize
        return nameError(file, preserveFileName)
    }

    private fun validateMultiple(
        files: List<SelectedFile>,
        allowedFileType: Array<String>?,
        blockEmptyFiles: Boolean,
        preserveFileName: Boolean,
        maxFileSizeBytes: Long,
        maxFileCount: Int,
    ): FileValidationError? {
        val countExceeded = files.size > maxFileCount
        val oversized = files.filter { it.sizeBytes > maxFileSizeBytes }
        if (countExceeded) {
            return if (oversized.isEmpty())
                FileValidationError.FileCountExceeded(maxFileCount)
            else
                FileValidationError.FileCountAndSizeExceeded(maxFileCount, maxFileSizeBytes)
        }
        if (oversized.isNotEmpty()) {
            return FileValidationError.FileSizeExceeded(maxFileSizeBytes, oversized.map { it.name })
        }
        for (file in files) {
            (contentError(file, allowedFileType, blockEmptyFiles) ?: nameError(file, preserveFileName))
                ?.let { return it }
        }
        return null
    }

    /** Type (blocked list + allowedFileType) and emptiness. */
    private fun contentError(
        file: SelectedFile,
        allowedFileType: Array<String>?,
        blockEmptyFiles: Boolean,
    ): FileValidationError? {
        if (BLOCKED_EXTENSIONS.contains(file.extension)) return FileValidationError.InvalidFileType
        if (!allowedFileType.isNullOrEmpty() && !matchesAllowedType(file, allowedFileType)) {
            return FileValidationError.InvalidFileType
        }
        if (blockEmptyFiles && file.sizeBytes == 0L) return FileValidationError.InvalidFileSize
        return null
    }

    /** Original name is uploaded when [preserveFileName] is on, so reject a name outside the set. */
    private fun nameError(file: SelectedFile, preserveFileName: Boolean): FileValidationError? {
        if (preserveFileName && !isValidFileName(file.name)) return FileValidationError.InvalidFileName
        return null
    }

    /**
     * Whether [file] matches any entry in [allowedFileType]. Each entry is a file extension
     * (`".pdf"` or `"pdf"`), an exact MIME type (`"application/pdf"`) or a MIME wildcard
     * (an `image/` prefix ending in `*`), not extension-only.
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
