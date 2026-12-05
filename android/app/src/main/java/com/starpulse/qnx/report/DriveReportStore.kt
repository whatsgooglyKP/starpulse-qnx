package com.starpulse.qnx.report

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class SavedReport(
    val pdfUri: Uri,
    val jsonUri: Uri,
    val pdfDisplayName: String,
    val jsonDisplayName: String,
)

/** Saves the Drive Report as PDF + JSON in Downloads/StarPulse and builds the share sheet. */
object DriveReportStore {

    fun save(context: Context, report: DriveReport, tiles: TileSource?, stampMs: Long = report.generatedAtMs): SavedReport {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(stampMs))
        val pdfName = "StarPulse_DriveReport_$stamp.pdf"
        val jsonName = "StarPulse_DriveReport_$stamp.json"
        val pdfBytes = DriveReportRenderer.renderPdf(report, tiles)
        val jsonBytes = report.toJson().toString(2).toByteArray(Charsets.UTF_8)
        val pdfUri = write(context, pdfName, "application/pdf", pdfBytes)
        val jsonUri = write(context, jsonName, "application/json", jsonBytes)
        return SavedReport(pdfUri, jsonUri, pdfName, jsonName)
    }

    fun shareIntent(pdfUri: Uri): Intent {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "application/pdf"
            putExtra(Intent.EXTRA_STREAM, pdfUri)
            putExtra(Intent.EXTRA_SUBJECT, DriveReport.TITLE)
            putExtra(Intent.EXTRA_TEXT, DriveReport.FOOTER)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(send, "Share Drive Report").apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    private fun write(context: Context, name: String, mime: String, bytes: ByteArray): Uri {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/StarPulse")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("MediaStore refused to create $name")
        try {
            resolver.openOutputStream(uri)?.use { it.write(bytes) }
                ?: throw IllegalStateException("Could not open $name for write")
            val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
        } catch (t: Throwable) {
            resolver.delete(uri, null, null)
            throw t
        }
        return uri
    }
}
