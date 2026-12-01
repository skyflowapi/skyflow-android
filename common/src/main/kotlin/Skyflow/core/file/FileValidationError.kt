package Skyflow.core.file

/**
 * A client-side file validation failure, carrying two message forms:
 *
 *  - [displayMessage] is shown on the element itself and may name the offending file(s).
 *  - [reportMessage] is what `uploadFiles(...)` hands back to the app and never contains a file name.
 *
 * Pure and contract-agnostic (no skyvault/flowvault types), so it lives in `common/` beside
 * [FileUploadValidator] and can be reused if flowvault adopts file upload.
 */
internal sealed class FileValidationError {
    object NoFileSelected : FileValidationError()
    object InvalidFileType : FileValidationError()
    object InvalidFileSize : FileValidationError()
    object InvalidFileName : FileValidationError()
    data class FileCountExceeded(val maxCount: Int) : FileValidationError()
    data class FileCountAndSizeExceeded(val maxCount: Int, val maxSize: Long) : FileValidationError()
    data class FileSizeExceeded(val maxSize: Long, val fileNames: List<String>) : FileValidationError()

    /** Always 400 — every client-side file failure is a validation error. */
    val code: Int get() = 400

    /** Shown on the element. May contain file names; the SDK draws it, the app never reads it. */
    val displayMessage: String
        get() = when (this) {
            is FileSizeExceeded ->
                if (fileNames.size > 1)
                    "${fileNames.joinToString(", ")} exceeds the ${sizeLabel(maxSize)} size limit. " +
                        "Remove it or choose a smaller file"
                else reportMessage
            else -> reportMessage
        }

    /** Returned to the app through `uploadFiles(...)`. Never contains a file name. */
    val reportMessage: String
        get() = when (this) {
            NoFileSelected -> "No File Selected"
            InvalidFileType -> "Invalid File Type."
            InvalidFileSize -> "Invalid File Size"
            InvalidFileName ->
                "Invalid File Name. Only alphanumeric characters and !-_.*() are allowed."
            is FileCountExceeded ->
                "You can upload up to $maxCount files. Remove file(s) to add more"
            is FileCountAndSizeExceeded ->
                "You can upload up to $maxCount files, each under ${sizeLabel(maxSize)}"
            is FileSizeExceeded ->
                "File exceeds the ${sizeLabel(maxSize)} size limit. Choose a smaller file"
        }
}

/** "32 MB" for a byte count, rounded to whole megabytes (decimal, matching the 32,000,000 cap). */
private fun sizeLabel(bytes: Long): String = "${Math.round(bytes / 1_000_000.0)} MB"
