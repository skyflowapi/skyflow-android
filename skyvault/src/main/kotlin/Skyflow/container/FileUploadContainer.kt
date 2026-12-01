package Skyflow

import Skyflow.collect.client.FileSelection
import Skyflow.core.Logger
import Skyflow.core.Messages
import Skyflow.core.file.FileUploadValidator
import Skyflow.core.file.FileValidationError
import Skyflow.core.file.SelectedFile
import Skyflow.core.getMessage
import Skyflow.utils.Utils
import android.content.Context
import org.json.JSONObject
import java.util.UUID

// File-upload operations on the legacy (v1) COLLECT container. Kept in the skyvault module so the
// file types never reach flowvault. Mirrors the shape of CollectContainer.create/collect.
private val fileTag = CollectContainer::class.qualifiedName

/**
 * Create a file-collection element from a [CollectElementInput] built with a [FileElementType] (the
 * same input/options classes as a text field). A distinct method name — not an overload of
 * `create(...)`, because the text `create(...)` already returns a [TextField]; returns a mountable
 * [FileInputElement] that the host adds to its layout like any other element.
 */
fun Container<CollectContainer>.createFileElement(
    context: Context,
    input: CollectElementInput,
    options: CollectElementOptions = CollectElementOptions()
): FileInputElement {
    Logger.info(
        fileTag,
        Messages.CREATED_COLLECT_ELEMENT.getMessage(input.label),
        configuration.options.logLevel
    )
    val element = FileInputElement(context, configuration.options.logLevel)
    element.setupFileField(input, options)
    fileElements.add(element)
    val uuid = UUID.randomUUID().toString()
    client.elementMap[uuid] = element
    element.uuid = uuid
    return element
}

/**
 * Upload every file selected across the container's file elements. Single entry point for both
 * [FileElementType.FILE_INPUT] (single) and [FileElementType.MULTI_FILE_INPUT] (multi) elements —
 * each selected file is uploaded directly and the vault assigns/uses the record id.
 *
 * Re-validates all file elements first and fails fast (no network request) if any is invalid. On
 * full success the callback receives `{ "fileUploadResponse": [...] }`; on total failure,
 * [Callback.onFailure] receives `{ "errorResponse": [...] }`; on partial failure, `onFailure`
 * receives both arrays.
 */
fun Container<CollectContainer>.uploadFiles(callback: Callback) {
    uploadFiles(metaData = null, callback = callback)
}

/**
 * Upload with per-record metadata. For every [FileElementType.MULTI_FILE_INPUT] element, the SDK
 * first inserts one record per selected file (`metaData` as the record fields) into the element's
 * table, then uploads each file attached to its new `skyflow_id`. [FileElementType.FILE_INPUT]
 * elements ignore `metaData` and upload directly. Pass an empty object or use the no-arg overload to
 * skip the insert step entirely.
 */
fun Container<CollectContainer>.uploadFiles(
    metaData: JSONObject?,
    callback: Callback,
    uploadOptions: FileUploadOptions? = null,
) {
    try {
        Utils.checkVaultDetails(client.configuration)
        val elements = fileElements.filterIsInstance<FileInputElement>()
        if (elements.isEmpty()) {
            throw SkyflowInternalError(
                SkyflowErrorCode.NO_FILE_ELEMENTS, fileTag, configuration.options.logLevel
            )
        }
        // Snapshot each element's selection once, up front, then validate and upload that same
        // snapshot. The upload runs only after an async token fetch, so re-reading the live selection
        // there could otherwise upload files the user picked after (and so past) validation.
        val selections = elements.map { FileSelection(it, it.getSelectedFiles()) }
        for (selection in selections) {
            // Setup/mount problems throw and are surfaced through constructErrorResponse below.
            checkFileElementConfig(selection.element)
            // A per-file validation failure is reported with its bare, name-free message (the same
            // wording the element shows), not thrown.
            val error = validateFileSelection(selection.element, selection.files)
            if (error != null) {
                callback.onFailure(Utils.constructErrorResponse(error.code, error.reportMessage))
                return
            }
        }
        (this.client as Client).apiClient.uploadFiles(this, selections, metaData, callback, uploadOptions)
    } catch (e: Exception) {
        callback.onFailure(Utils.constructErrorResponse(e))
    }
}

/** Upload with [FileUploadOptions] (timeout / progress) and no per-record metadata. */
fun Container<CollectContainer>.uploadFiles(callback: Callback, uploadOptions: FileUploadOptions) {
    uploadFiles(metaData = null, callback = callback, uploadOptions = uploadOptions)
}

/**
 * Cancel the container's in-flight `uploadFiles(...)`, if any. Files that had not finished resolve as
 * cancellation errors in the upload callback.
 */
fun Container<CollectContainer>.cancelFileUploads() {
    (this.client as Client).apiClient.cancelFileUploads(this)
}

/** Setup/mount checks that are errors regardless of the files picked. Throws on the first problem. */
internal fun Container<CollectContainer>.checkFileElementConfig(element: FileInputElement) {
    val logLevel = configuration.options.logLevel

    if (!element.isAttachedToWindow()) {
        throw SkyflowInternalError(
            SkyflowErrorCode.FILE_UPLOAD_ELEMENT_NOT_MOUNTED, fileTag, logLevel
        )
    }
    if (element.tableName.isEmpty()) {
        throw SkyflowInternalError(
            SkyflowErrorCode.MISSING_TABLE_IN_ELEMENT, fileTag, logLevel,
            arrayOf(element.fileType.name)
        )
    }
    if (element.columnName.isEmpty()) {
        throw SkyflowInternalError(
            SkyflowErrorCode.MISSING_COLUMN, fileTag, logLevel,
            arrayOf(element.fileType.name)
        )
    }
}

/** Per-file validation for one element's selection; returns the first failure, or null when valid. */
internal fun FileInputElement.validateFileSelection(files: List<SelectedFile>): FileValidationError? =
    FileUploadValidator.validate(
        files = files,
        isMultiple = isMultiple,
        required = isRequired,
        allowedFileType = collectOptions.allowedFileType,
        blockEmptyFiles = collectOptions.blockEmptyFiles,
        preserveFileName = collectOptions.preserveFileName,
        maxFileSizeBytes = effectiveMaxFileSizeBytes(),
        maxFileCount = effectiveMaxFileCount(),
    )

internal fun Container<CollectContainer>.validateFileSelection(
    element: FileInputElement,
    files: List<SelectedFile>,
): FileValidationError? = element.validateFileSelection(files)
