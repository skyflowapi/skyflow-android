package com.Skyflow

import Skyflow.core.file.FileUploadValidator
import Skyflow.core.file.FileValidationError
import Skyflow.core.file.SelectedFile
import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Unit tests for the shared client-side file validator ([FileUploadValidator]). Covers the count,
 * type, empty, size and name rules, the two message forms (display vs report), the name-sanitizing
 * helper, and the exported constants. [FileUploadValidator.validate] returns a [FileValidationError]
 * (or null) rather than throwing.
 */
@RunWith(RobolectricTestRunner::class)
class FileUploadValidatorTest {

    private fun file(name: String, size: Long = 100L): SelectedFile =
        SelectedFile(Uri.parse("content://test/$name"), name, size, "application/octet-stream")

    private fun file(name: String, mime: String?, size: Long = 100L): SelectedFile =
        SelectedFile(Uri.parse("content://test/$name"), name, size, mime)

    /** Validate a single-file element's selection. */
    private fun single(
        file: SelectedFile,
        allowed: Array<String>? = null,
        blockEmpty: Boolean = false,
        preserve: Boolean = false,
        maxSize: Long = 32_000_000L,
        required: Boolean = false,
    ): FileValidationError? = FileUploadValidator.validate(
        listOf(file), isMultiple = false, required = required, allowedFileType = allowed,
        blockEmptyFiles = blockEmpty, preserveFileName = preserve, maxFileSizeBytes = maxSize,
        maxFileCount = 1,
    )

    /** Validate a multi-file element's selection. */
    private fun multi(
        files: List<SelectedFile>,
        allowed: Array<String>? = null,
        blockEmpty: Boolean = false,
        preserve: Boolean = false,
        maxSize: Long = 32_000_000L,
        maxCount: Int = 4,
        required: Boolean = false,
    ): FileValidationError? = FileUploadValidator.validate(
        files, isMultiple = true, required = required, allowedFileType = allowed,
        blockEmptyFiles = blockEmpty, preserveFileName = preserve, maxFileSizeBytes = maxSize,
        maxFileCount = maxCount,
    )

    private fun type(file: SelectedFile, allowed: Array<String>?) = single(file, allowed)

    // --- constants ---

    @Test
    fun singleFileCapIs32MillionBytes() {
        assertEquals(32_000_000L, FileUploadValidator.SINGLE_FILE_MAX_BYTES)
    }

    @Test
    fun defaultMaxFileCountIsFour() {
        assertEquals(4, FileUploadValidator.DEFAULT_MAX_FILE_COUNT)
    }

    // --- count / required ---

    @Test
    fun requiredWithNoFilesIsNoFileSelected() {
        val result = FileUploadValidator.validate(
            emptyList(), isMultiple = false, required = true, allowedFileType = null,
            blockEmptyFiles = false, preserveFileName = false, maxFileSizeBytes = 32_000_000L,
            maxFileCount = 1,
        )
        assertTrue(result is FileValidationError.NoFileSelected)
    }

    @Test
    fun notRequiredWithNoFilesIsValid() {
        assertNull(multi(emptyList(), required = false))
    }

    @Test
    fun countWithinMaxIsValid() {
        assertNull(multi(listOf(file("a.pdf"), file("b.pdf"), file("c.pdf")), maxCount = 4))
    }

    @Test
    fun countOverMaxIsFileCountExceeded() {
        val result = multi(List(5) { file("f$it.pdf") }, maxCount = 4)
        assertTrue(result is FileValidationError.FileCountExceeded)
    }

    @Test
    fun countAndSizeOverMaxIsCombinedError() {
        val files = List(5) { file("f$it.pdf", size = 6_000_000L) }
        val result = multi(files, maxSize = 5_000_000L, maxCount = 4)
        assertTrue(result is FileValidationError.FileCountAndSizeExceeded)
    }

    // --- type ---

    @Test
    fun blockedExtensionIsInvalidFileTypeEvenWhenAllowedListIsEmpty() {
        for (blocked in listOf("app.exe", "a.zip", "a.rar", "a.deb", "a.apk")) {
            assertTrue(single(file(blocked)) is FileValidationError.InvalidFileType)
        }
    }

    @Test
    fun extensionNotInAllowedListIsInvalidFileType() {
        assertTrue(type(file("photo.gif"), arrayOf(".pdf", ".png")) is FileValidationError.InvalidFileType)
    }

    @Test
    fun extensionInAllowedListIsValid() {
        // Allowed list is matched case-insensitively and with or without the dot.
        assertNull(type(file("photo.PNG"), arrayOf(".pdf", "png")))
    }

    @Test
    fun blockedExtensionWithTrailingWhitespaceIsStillInvalid() {
        for (blocked in listOf("app.apk ", "archive.zip ", "run.EXE ")) {
            assertTrue(single(file(blocked)) is FileValidationError.InvalidFileType)
        }
    }

    @Test
    fun allowedExtensionWithTrailingWhitespaceIsValid() {
        assertNull(type(file("statement.pdf "), arrayOf(".pdf")))
    }

    @Test
    fun anyNonBlockedTypeIsValidWhenNoAllowedList() {
        assertNull(single(file("notes.txt")))
    }

    @Test
    fun exactMimeTypeInAllowedListIsValid() {
        assertNull(type(file("statement.pdf", "application/pdf"), arrayOf("application/pdf")))
    }

    @Test
    fun exactMimeTypeNotInAllowedListIsInvalid() {
        assertTrue(type(file("photo.png", "image/png"), arrayOf("application/pdf")) is FileValidationError.InvalidFileType)
    }

    @Test
    fun mimeTypeMatchesEvenWhenExtensionIsNotInTheList() {
        assertNull(type(file("scan", "application/pdf"), arrayOf("application/pdf")))
    }

    @Test
    fun mimeWildcardAcceptsAnyMatchingSubtype() {
        assertNull(type(file("pic.jpg", "image/jpeg"), arrayOf("image/*")))
        assertNull(type(file("pic.png", "image/png"), arrayOf("image/*")))
    }

    @Test
    fun mimeWildcardRejectsNonMatchingType() {
        assertTrue(type(file("doc.pdf", "application/pdf"), arrayOf("image/*")) is FileValidationError.InvalidFileType)
    }

    @Test
    fun mixedExtensionAndMimeAndWildcardListMatchesAny() {
        val allowed = arrayOf(".pdf", "image/*", "text/csv")
        assertNull(type(file("a.pdf", "application/octet-stream"), allowed)) // by extension
        assertNull(type(file("b.heic", "image/heic"), allowed))             // by wildcard
        assertNull(type(file("c.csv", "text/csv"), allowed))                // by exact MIME
        assertTrue(type(file("d.mov", "video/quicktime"), allowed) is FileValidationError.InvalidFileType)
    }

    @Test
    fun unresolvedMimeCannotSatisfyAMimeOnlyAllowList() {
        assertTrue(type(file("mystery", mime = null), arrayOf("application/pdf")) is FileValidationError.InvalidFileType)
    }

    // --- empty / size ---

    @Test
    fun emptyFileIsInvalidFileSizeOnlyWhenBlockEmptyFilesIsOn() {
        assertTrue(single(file("empty.pdf", size = 0L), blockEmpty = true) is FileValidationError.InvalidFileSize)
        assertNull(single(file("empty.pdf", size = 0L), blockEmpty = false))
    }

    @Test
    fun fileOverSizeCapIsInvalidFileSize() {
        assertTrue(single(file("big.pdf", size = 32_000_001L)) is FileValidationError.InvalidFileSize)
    }

    @Test
    fun fileAtSizeCapIsValid() {
        assertNull(single(file("ok.pdf", size = 32_000_000L)))
    }

    @Test
    fun multiOverPerFileSizeIsFileSizeExceeded() {
        val result = multi(listOf(file("ok.pdf"), file("big.pdf", size = 6_000_000L)), maxSize = 5_000_000L)
        assertTrue(result is FileValidationError.FileSizeExceeded)
    }

    // --- name (preserveFileName) ---

    @Test
    fun nameWithSpacesIsInvalidFileNameWhenPreserveFileNameIsOn() {
        assertTrue(single(file("my vacation photo.jpg"), preserve = true) is FileValidationError.InvalidFileName)
    }

    @Test
    fun invalidNameIsValidWhenPreserveFileNameIsOff() {
        assertNull(single(file("my vacation photo.jpg"), preserve = false))
    }

    @Test
    fun validNameIsValidWhenPreserveFileNameIsOn() {
        assertNull(single(file("invoice-2024_final(1).pdf"), preserve = true))
    }

    @Test
    fun nameWithTrailingWhitespaceIsValidWhenPreserveFileNameIsOn() {
        assertNull(single(file("statement.pdf "), preserve = true))
    }

    @Test
    fun isValidFileNameMatchesTheAllowedSet() {
        assertTrue(FileUploadValidator.isValidFileName("invoice-2024_final(1).pdf"))
        assertTrue(FileUploadValidator.isValidFileName("a!b_c.d*e.png"))
        assertFalse(FileUploadValidator.isValidFileName("my photo.jpg")) // space
        assertFalse(FileUploadValidator.isValidFileName("résumé.pdf"))   // non-ASCII
        assertFalse(FileUploadValidator.isValidFileName("   "))          // blank
    }

    // --- message wording (parity with the other native SDK) ---

    @Test
    fun reportMessagesUseTheSharedWordingAndNoFileNames() {
        assertEquals("Invalid File Type.", type(file("a.gif"), arrayOf(".pdf"))!!.reportMessage)
        assertEquals("Invalid File Size", single(file("e.pdf", size = 0L), blockEmpty = true)!!.reportMessage)
        assertEquals("Invalid File Size", single(file("big.pdf", size = 32_000_001L))!!.reportMessage)
        assertEquals(
            "Invalid File Name. Only alphanumeric characters and !-_.*() are allowed.",
            single(file("a b.pdf"), preserve = true)!!.reportMessage,
        )
        assertEquals(
            "No File Selected",
            FileUploadValidator.validate(
                emptyList(), isMultiple = false, required = true, allowedFileType = null,
                blockEmptyFiles = false, preserveFileName = false, maxFileSizeBytes = 32_000_000L,
                maxFileCount = 1,
            )!!.reportMessage,
        )
        assertEquals(
            "You can upload up to 4 files. Remove file(s) to add more",
            multi(List(5) { file("f$it.pdf") }, maxCount = 4)!!.reportMessage,
        )
    }

    @Test
    fun multiSizeDisplayMessageNamesFilesButReportMessageDoesNot() {
        val result = multi(
            listOf(file("big1.pdf", size = 6_000_000L), file("big2.pdf", size = 7_000_000L)),
            maxSize = 5_000_000L, maxCount = 4,
        )!!
        assertEquals("File exceeds the 5 MB size limit. Choose a smaller file", result.reportMessage)
        assertFalse(result.reportMessage.contains("big1.pdf"))
        assertTrue(result.displayMessage.contains("big1.pdf"))
        assertTrue(result.displayMessage.contains("big2.pdf"))
    }

    // --- sanitizeFileName ---

    @Test
    fun sanitizeReplacesSpacesAndUnsafeCharsKeepingExtension() {
        assertEquals("my_photo.jpg", FileUploadValidator.sanitizeFileName("my photo.jpg"))
        assertEquals("in_voice_.pdf", FileUploadValidator.sanitizeFileName("in voice#.pdf"))
        assertEquals("r__sum__.pdf", FileUploadValidator.sanitizeFileName("ré sumé .pdf"))
    }

    @Test
    fun sanitizeLeavesAlreadyValidNamesUnchanged() {
        assertEquals(
            "invoice-2024_final(1).pdf",
            FileUploadValidator.sanitizeFileName("invoice-2024_final(1).pdf")
        )
    }

    @Test
    fun sanitizeFallsBackToFileForBlankNames() {
        assertEquals("file", FileUploadValidator.sanitizeFileName(""))
        assertEquals("file", FileUploadValidator.sanitizeFileName("   "))
    }
}
