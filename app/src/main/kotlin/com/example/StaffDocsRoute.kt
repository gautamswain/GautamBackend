package com.example

import io.ktor.http.*
import io.ktor.http.content.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.security.MessageDigest
import java.sql.Connection
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

@Serializable
data class StaffDocItem(
    val fileName: String,
    val viewUrl: String,
    val downloadUrl: String,
    val sizeBytes: Long,
    val categories: List<String> = emptyList(),
    val source: String = "",
    val uploadedAt: String = ""
)

@Serializable
data class StaffDocsResponse(
    val code: String,
    val employeeName: String,
    val folderName: String,
    val folderUrl: String,
    val summaryFileUrl: String,
    val newlySaved: List<String>,
    val skippedDuplicates: List<String>,
    val files: List<StaffDocItem>,
    val statusMap: Map<String, String>,
    val masterData: Map<String, String> = emptyMap(),
    val extractedData: Map<String, String> = emptyMap(),
    val verifiedSummary: String,
    val alerts: List<String>,
    val summaryText: String,
    val summaryHtml: String = ""
)

@Serializable
data class StaffDocsListResponse(
    val code: String,
    val employeeName: String,
    val folderName: String,
    val folderExists: Boolean,
    val folderUrl: String,
    val totalFiles: Int,
    val files: List<StaffDocItem>,
    val statusMap: Map<String, String>,
    val verifiedSummary: String
)

private data class StaffFileInfo(
    val adkrCode: String,
    val digits: String,
    val folderName: String,
    val summaryFileName: String
)

private data class AuditRow(
    val driveFileId: String,
    val fileName: String,
    val viewUrl: String,
    val downloadUrl: String,
    val sha256Hash: String,
    val categories: List<String>,
    val sizeBytes: Long,
    val source: String,
    val uploadedAt: String
)

private object StaffDocsHelper {
    const val MAX_BATCH_BYTES = 25L * 1024L * 1024L
    private val IST = ZoneId.of("Asia/Kolkata")
    private val STAMP_FMT = DateTimeFormatter.ofPattern("dd-MM-yyyy hh:mm:ss a")
    private val FILE_NAME_STAMP = DateTimeFormatter.ofPattern("ddMMyyyy_HHmmss")
    private val ALLOWED_EXT = Regex("\\.(pdf|jpe?g|png|webp|docx?|txt|csv)$", RegexOption.IGNORE_CASE)

    private val CATEGORY_TO_STATUS_KEY = linkedMapOf(
        "PAN" to ("pan" to "PAN verified OK"),
        "Aadhaar" to ("aadhaar" to "Aadhaar verified OK"),
        "Bank Account" to ("accountNumber" to "Account number verified OK"),
        "IFSC" to ("ifscCode" to "IFSC code verified OK"),
        "Driving Licence" to ("drivingLicence" to "Driving licence verified OK"),
        "Voter Card" to ("voterCard" to "Voter card verified OK"),
        "Biodata" to ("biodata" to "Biodata verified OK"),
        "Matric Certificate" to ("matricCertificate" to "Matric certificate verified OK"),
        "Intermediate Certificate" to ("intermediateCertificate" to "Intermediate certificate verified OK"),
        "Graduation Certificate" to ("graduationCertificate" to "Graduation certificate verified OK"),
        "Passport Photo" to ("passportPhoto" to "Passport photo verified OK"),
        "Police Verification" to ("policeVerification" to "Police verification verified OK")
    )

    private val MISSING_STATUS_DEFAULTS = linkedMapOf(
        "pan" to "PAN missing / not matched",
        "aadhaar" to "Aadhaar missing / not matched",
        "accountNumber" to "Account number missing / not matched",
        "ifscCode" to "IFSC code missing / not matched",
        "drivingLicence" to "Driving licence missing",
        "voterCard" to "Voter card missing",
        "biodata" to "Biodata missing",
        "matricCertificate" to "Matric certificate missing",
        "intermediateCertificate" to "Intermediate certificate missing",
        "graduationCertificate" to "Graduation certificate missing",
        "passportPhoto" to "Passport photo missing",
        "policeVerification" to "Police verification missing"
    )

    fun isApiKeyValid(headerKey: String?): Boolean {
        val expected = System.getenv("STAFF_DOCS_API_KEY")?.trim().orEmpty()
        if (expected.isBlank()) return false
        val supplied = headerKey?.trim().orEmpty()
        return MessageDigest.isEqual(
            expected.toByteArray(Charsets.UTF_8),
            supplied.toByteArray(Charsets.UTF_8)
        )
    }

    fun normalizeCode(raw: String): StaffFileInfo? {
        val match = Regex("\\bADKR\\s*(\\d+)\\b", RegexOption.IGNORE_CASE).find(raw) ?: return null
        val digits = match.groupValues[1].padStart(4, '0')
        return StaffFileInfo(
            adkrCode = "ADKR$digits",
            digits = digits,
            folderName = "FILE$digits",
            summaryFileName = "summary$digits.txt"
        )
    }

    fun isSupportedLeaf(fileName: String): Boolean = ALLOWED_EXT.containsMatchIn(fileName)

    fun sanitizeFileName(name: String): String {
        val cleaned = name.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim()
        return cleaned.ifBlank { "document.bin" }
    }

    fun ensureUniqueFileName(desired: String, existingNamesLower: Set<String>): String {
        if (desired.lowercase() !in existingNamesLower) return desired
        val dot = desired.lastIndexOf('.')
        val stamp = ZonedDateTime.now(IST).format(FILE_NAME_STAMP)
        return if (dot > 0) {
            "${desired.substring(0, dot)}_$stamp${desired.substring(dot)}"
        } else {
            "${desired}_$stamp"
        }
    }

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    fun nowIstDisplay(): String = ZonedDateTime.now(IST).format(STAMP_FMT) + " IST"

    fun ensureAuditTable(conn: Connection) {
        val sql = """
            CREATE TABLE IF NOT EXISTS StaffDocAudit (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                code_2 TEXT NOT NULL,
                folder_name TEXT NOT NULL,
                file_name TEXT NOT NULL,
                drive_file_id TEXT,
                view_url TEXT,
                download_url TEXT,
                sha256_hash TEXT NOT NULL,
                doc_category TEXT,
                size_bytes INTEGER,
                source TEXT,
                uploaded_at TEXT,
                UNIQUE(code_2, sha256_hash)
            );
        """.trimIndent()
        conn.createStatement().use { it.execute(sql) }
    }

    fun loadAuditRows(conn: Connection, code2: String): List<AuditRow> {
        val sql = """
            SELECT drive_file_id, file_name, view_url, download_url, sha256_hash,
                   doc_category, size_bytes, source, uploaded_at
            FROM StaffDocAudit
            WHERE UPPER(TRIM(code_2)) = UPPER(TRIM(?))
            ORDER BY file_name ASC
        """.trimIndent()
        val rows = mutableListOf<AuditRow>()
        conn.prepareStatement(sql).use { stmt ->
            stmt.setString(1, code2)
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    val cats = rs.getString("doc_category")
                        .orEmpty()
                        .split(",")
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                    rows.add(
                        AuditRow(
                            driveFileId = rs.getString("drive_file_id").orEmpty(),
                            fileName = rs.getString("file_name").orEmpty(),
                            viewUrl = rs.getString("view_url").orEmpty(),
                            downloadUrl = rs.getString("download_url").orEmpty(),
                            sha256Hash = rs.getString("sha256_hash").orEmpty(),
                            categories = cats,
                            sizeBytes = rs.getLong("size_bytes"),
                            source = rs.getString("source").orEmpty(),
                            uploadedAt = rs.getString("uploaded_at").orEmpty()
                        )
                    )
                }
            }
        }
        return rows
    }

    fun insertAuditRow(
        conn: Connection,
        info: StaffFileInfo,
        driveItem: DriveItem,
        sha256: String,
        categories: List<String>,
        source: String,
        uploadedAt: String
    ) {
        val sql = """
            INSERT INTO StaffDocAudit
                (code_2, folder_name, file_name, drive_file_id, view_url, download_url,
                 sha256_hash, doc_category, size_bytes, source, uploaded_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(code_2, sha256_hash) DO UPDATE SET
                file_name = excluded.file_name,
                drive_file_id = excluded.drive_file_id,
                view_url = excluded.view_url,
                download_url = excluded.download_url,
                doc_category = excluded.doc_category,
                size_bytes = excluded.size_bytes
        """.trimIndent()
        conn.prepareStatement(sql).use { stmt ->
            stmt.setString(1, info.adkrCode)
            stmt.setString(2, info.folderName)
            stmt.setString(3, driveItem.name)
            stmt.setString(4, driveItem.id)
            stmt.setString(5, driveItem.viewUrl)
            stmt.setString(6, driveItem.downloadUrl)
            stmt.setString(7, sha256)
            stmt.setString(8, categories.distinct().joinToString(", "))
            stmt.setLong(9, driveItem.sizeBytes)
            stmt.setString(10, source)
            stmt.setString(11, uploadedAt)
            stmt.execute()
        }
    }

    fun updateAuditCategories(conn: Connection, code2: String, driveFileId: String, categories: List<String>) {
        val sql = """
            UPDATE StaffDocAudit
            SET doc_category = ?
            WHERE UPPER(TRIM(code_2)) = UPPER(TRIM(?)) AND drive_file_id = ?
        """.trimIndent()
        conn.prepareStatement(sql).use { stmt ->
            stmt.setString(1, categories.distinct().joinToString(", "))
            stmt.setString(2, code2)
            stmt.setString(3, driveFileId)
            stmt.execute()
        }
    }

    fun fetchMasterFlexible(conn: Connection, info: StaffFileInfo): KycMasterRecord? {
        KycDocumentVerifier.fetchMasterRecord(conn, info.adkrCode)?.let { return it }
        val unpadded = "ADKR${info.digits.toInt()}"
        if (unpadded != info.adkrCode) {
            return KycDocumentVerifier.fetchMasterRecord(conn, unpadded)
        }
        return null
    }

    fun buildMergedStatusMap(
        allAuditRows: List<AuditRow>,
        freshStatusMap: Map<String, String>?
    ): Map<String, String> {
        val merged = LinkedHashMap<String, String>(MISSING_STATUS_DEFAULTS)

        allAuditRows.forEach { row ->
            row.categories.forEach { cat ->
                CATEGORY_TO_STATUS_KEY[cat]?.let { (key, okText) ->
                    merged[key] = okText
                }
            }
        }

        freshStatusMap?.forEach { (key, value) ->
            if (value.contains("OK", ignoreCase = true) || key !in merged) {
                merged[key] = value
            }
        }
        return merged
    }

    fun buildSummaryText(
        info: StaffFileInfo,
        empName: String,
        folderUrl: String,
        items: List<StaffDocItem>,
        statusMap: Map<String, String>,
        extractedData: Map<String, String>,
        ocrDetails: List<FileOcrDetail>,
        alerts: List<String>
    ): String {
        val lines = mutableListOf(
            "ADHIKAR MICROFINANCE PVT. LTD. — EMPLOYEE DOCUMENT AUDIT SUMMARY",
            "==================================================================",
            "Employee Name : ${empName.ifBlank { "N/A" }}",
            "Employee Code : ${info.adkrCode}",
            "Folder Name   : ${info.folderName}",
            "Folder Link   : $folderUrl",
            "Last Checked  : ${nowIstDisplay()}",
            "Total Files   : ${items.size}",
            "Status Summary: ${statusMap.values.joinToString(", ")}",
            "",
            "Files Checked (${items.size}):"
        )

        items.forEachIndexed { idx, item ->
            val kb = ((item.sizeBytes + 1023L) / 1024L).coerceAtLeast(1L)
            val catLabel = if (item.categories.isNotEmpty()) " [${item.categories.joinToString(", ")}]" else ""
            lines.add("  ${idx + 1}. ${item.fileName} ($kb KB)$catLabel -> ${item.viewUrl}")
        }

        if (extractedData.isNotEmpty()) {
            lines.add("")
            lines.add("Extracted Fields:")
            extractedData.forEach { (k, v) -> lines.add("  - $k: $v") }
        }

        if (ocrDetails.isNotEmpty()) {
            lines.add("")
            lines.add("Latest OCR Run:")
            ocrDetails.forEach { fp ->
                val cats = if (fp.matchedCategories.isNotEmpty()) fp.matchedCategories.joinToString(", ") else "None"
                lines.add("  - ${fp.fileName} [${fp.ocrEngineUsed}] -> Matched: $cats")
            }
        }

        if (alerts.isNotEmpty()) {
            lines.add("")
            lines.add("Manual Review Alerts:")
            alerts.forEach { lines.add("  - $it") }
        }

        return lines.joinToString("\n")
    }

    fun buildComparisonHtml(
        info: StaffFileInfo,
        empName: String,
        folderUrl: String,
        summaryFileUrl: String,
        items: List<StaffDocItem>,
        masterMap: Map<String, String>,
        extractedMap: Map<String, String>,
        statusMap: Map<String, String>
    ): String {
        fun findFileForCategory(categoryName: String?): StaffDocItem? {
            if (categoryName.isNullOrBlank()) return null
            return items.firstOrNull { item ->
                item.categories.any { it.equals(categoryName, ignoreCase = true) }
            }
        }

        fun row(label: String, key: String, statusKey: String, categoryName: String?): String {
            val mVal = masterMap[key].orEmpty().ifBlank { "-" }
            val matchedFile = findFileForCategory(categoryName)
            val dVal = extractedMap[key].orEmpty().ifBlank {
                if (matchedFile != null) "Available" else "Nil"
            }
            val rawStatus = statusMap[statusKey].orEmpty()
            val status = when {
                rawStatus.contains("OK", ignoreCase = true) -> "OK"
                rawStatus.contains("missing", ignoreCase = true) -> "Missing"
                else -> "Pending"
            }
            val color = if (status == "OK") "#1b5e20" else "#b71c1c"
            val fileLinkHtml = if (matchedFile != null && matchedFile.viewUrl.isNotBlank()) {
                """<a href="${matchedFile.viewUrl}" target="_blank" style="color:#1d4ed8;text-decoration:none;font-weight:bold;">View File</a>"""
            } else {
                "-"
            }

            return """
                <tr>
                    <td style="border:1px solid #444;padding:6px 10px;">$label</td>
                    <td style="border:1px solid #444;padding:6px 10px;text-align:center;">$mVal</td>
                    <td style="border:1px solid #444;padding:6px 10px;text-align:center;">$dVal</td>
                    <td style="border:1px solid #444;padding:6px 10px;text-align:center;">$fileLinkHtml</td>
                    <td style="border:1px solid #444;padding:6px 10px;font-weight:bold;color:$color;text-align:center;">$status</td>
                </tr>
            """.trimIndent()
        }

        return """
            <div style="font-family:Arial,sans-serif;font-size:13px;">
                <table style="border-collapse:collapse;width:100%;max-width:860px;">
                    <tr style="background:#f3f4f6;">
                        <td style="border:1px solid #444;padding:6px 10px;font-weight:bold;">Name:</td>
                        <td style="border:1px solid #444;padding:6px 10px;font-weight:bold;" colspan="2">$empName</td>
                        <td style="border:1px solid #444;padding:6px 10px;font-weight:bold;">Code:</td>
                        <td style="border:1px solid #444;padding:6px 10px;font-weight:bold;">${info.adkrCode}</td>
                    </tr>
                    <tr style="background:#e5e7eb;font-weight:bold;text-align:center;">
                        <td style="border:1px solid #444;padding:6px 10px;">Particulars</td>
                        <td style="border:1px solid #444;padding:6px 10px;">Masterdata</td>
                        <td style="border:1px solid #444;padding:6px 10px;">Documents</td>
                        <td style="border:1px solid #444;padding:6px 10px;">File Link</td>
                        <td style="border:1px solid #444;padding:6px 10px;">Status</td>
                    </tr>
                    ${row("Adhar", "aadhaar", "aadhaar", "Aadhaar")}
                    ${row("PAN", "pan", "pan", "PAN")}
                    ${row("Bank Ac:", "accountNumber", "accountNumber", "Bank Account")}
                    ${row("IFSC Code", "ifscCode", "ifscCode", "IFSC")}
                    ${row("VID", "voterCard", "voterCard", "Voter Card")}
                    ${row("Driving Licence", "drivingLicence", "drivingLicence", "Driving Licence")}
                    ${row("Police Verification", "policeVerification", "policeVerification", "Police Verification")}
                    ${row("DOB", "dob", "dob", null)}
                    ${row("Biodata / Resume", "biodata", "biodata", "Biodata")}
                    ${row("Matric (10th) Certificate", "matricCertificate", "matricCertificate", "Matric Certificate")}
                    ${row("Intermediate (+2) Certificate", "intermediateCertificate", "intermediateCertificate", "Intermediate Certificate")}
                    ${row("Graduation / Higher Qualification", "graduationCertificate", "graduationCertificate", "Graduation Certificate")}
                    ${row("Passport Size Photo", "passportPhoto", "passportPhoto", "Passport Photo")}
                </table>
                <p style="margin-top:8px;font-size:12px;">
                    Files in Drive: <b>${items.size}</b> |
                    <a href="$folderUrl">Open Folder</a> |
                    <a href="$summaryFileUrl">summary${info.digits}.txt</a>
                </p>
            </div>
        """.trimIndent()
    }
}

fun Route.staffDocsRoutes(
    dbConnectionProvider: () -> Connection,
    driveService: GoogleDriveService
) {

    // 1) COMMON UPLOAD + DEDUPE + OCR/GEMINI + DRIVE FILExxxx + summaryxxxx.txt
    post("/api/staff-docs/upload") {
        if (!StaffDocsHelper.isApiKeyValid(call.request.header("x-api-key"))) {
            return@post call.respond(HttpStatusCode.Unauthorized, mapOf("error" to "Invalid or missing x-api-key"))
        }

        var rawCode = call.request.queryParameters["code"].orEmpty()
        var source = call.request.queryParameters["source"].orEmpty().ifBlank { "API" }
        var recheckAll = call.request.queryParameters["recheckAll"].equals("true", ignoreCase = true)
        val formFields = mutableMapOf<String, String>()
        val uploadedFiles = mutableListOf<Pair<String, ByteArray>>()
        var rawUploadTotal = 0L

        try {
            val contentType = call.request.contentType()
            if (contentType.match(ContentType.MultiPart.Any)) {
                val multipart = call.receiveMultipart()
                multipart.forEachPart { part ->
                    try {
                        when (part) {
                            is PartData.FormItem -> {
                                val key = part.name?.trim()?.lowercase().orEmpty()
                                val value = part.value.trim()
                                if (key.isNotEmpty() && value.isNotEmpty()) {
                                    formFields[key] = value
                                    when (key) {
                                        "code", "empcode" -> rawCode = value
                                        "source" -> source = value.uppercase()
                                        "recheckall" -> recheckAll = value.equals("true", ignoreCase = true)
                                    }
                                }
                            }
                            is PartData.FileItem -> {
                                val fileName = part.originalFileName ?: "upload.bin"
                                val bytes = part.streamProvider().readBytes()
                                if (bytes.isNotEmpty()) {
                                    rawUploadTotal += bytes.size
                                    if (rawUploadTotal > StaffDocsHelper.MAX_BATCH_BYTES) {
                                        throw IllegalStateException("Upload exceeded maximum limit of 25 MB")
                                    }
                                    uploadedFiles.add(fileName to bytes)
                                }
                            }
                            else -> {}
                        }
                    } finally {
                        part.dispose()
                    }
                }
            } else if (contentType.match(ContentType.Application.FormUrlEncoded)) {
                val params = call.receiveParameters()
                params.forEach { key, values ->
                    val k = key.trim().lowercase()
                    val v = values.firstOrNull()?.trim().orEmpty()
                    if (k.isNotEmpty() && v.isNotEmpty()) {
                        formFields[k] = v
                        when (k) {
                            "code", "empcode" -> rawCode = v
                            "source" -> source = v.uppercase()
                            "recheckall" -> recheckAll = v.equals("true", ignoreCase = true)
                        }
                    }
                }
            }

            val info = StaffDocsHelper.normalizeCode(rawCode)
                ?: return@post call.respond(HttpStatusCode.BadRequest, mapOf("error" to "Invalid or missing ADKR code"))

            if (uploadedFiles.isEmpty() && !recheckAll) {
                return@post call.respond(HttpStatusCode.BadRequest, mapOf("error" to "No files uploaded"))
            }

            val response = withContext(Dispatchers.IO) {
                val alerts = mutableListOf<String>()
                val rootId = driveService.resolveRootFolderId()
                val folder = driveService.findOrCreateFolderExact(rootId, info.folderName)
                val existingDriveFiles = driveService.listFilesInFolder(folder.id)
                    .filter { !it.name.equals(info.summaryFileName, ignoreCase = true) }

                val (master, existingAuditRows) = dbConnectionProvider().use { conn ->
                    StaffDocsHelper.ensureAuditTable(conn)
                    val dbMaster = StaffDocsHelper.fetchMasterFlexible(conn, info)
                    val merged = KycDocumentVerifier.mergeMasterWithFormFallback(dbMaster, info.adkrCode, formFields)
                        ?: throw IllegalArgumentException("Employee ${info.adkrCode} not found in MasterData")
                    merged to StaffDocsHelper.loadAuditRows(conn, info.adkrCode)
                }

                // Backfill SHA-256 for any legacy Drive files not yet tracked in StaffDocAudit
                val trackedDriveIds = existingAuditRows.map { it.driveFileId }.toSet()
                val knownHashes = existingAuditRows.map { it.sha256Hash }.toMutableSet()
                val untrackedLegacy = existingDriveFiles.filter { it.id !in trackedDriveIds }
                val legacyToInsert = mutableListOf<Pair<DriveItem, String>>()
                var backfillBytes = 0L

                for (legacy in untrackedLegacy) {
                    if ((backfillBytes + legacy.sizeBytes) > StaffDocsHelper.MAX_BATCH_BYTES) {
                        alerts.add("\"${legacy.name}\" skipped from hash backfill (25 MB limit)")
                        continue
                    }
                    try {
                        val bytes = driveService.downloadFileBytes(legacy.id)
                        backfillBytes += bytes.size
                        val hash = StaffDocsHelper.sha256Hex(bytes)
                        legacyToInsert.add(legacy to hash)
                        knownHashes.add(hash)
                    } catch (e: Exception) {
                        alerts.add("Legacy backfill warning for \"${legacy.name}\": ${e.message}")
                    }
                }

                if (legacyToInsert.isNotEmpty()) {
                    dbConnectionProvider().use { conn ->
                        legacyToInsert.forEach { (legacy, hash) ->
                            StaffDocsHelper.insertAuditRow(
                                conn, info, legacy, hash, emptyList(), "LEGACY_DRIVE", legacy.modifiedTime
                            )
                        }
                    }
                }

                // Unzip & Pass 1 OCR on newly uploaded files
                val flattenedUploads = if (uploadedFiles.isNotEmpty()) {
                    KycDocumentVerifier.extractFilesAndTextPass1(uploadedFiles)
                } else {
                    emptyList()
                }

                val skippedDuplicates = mutableListOf<String>()
                val docsToVerifyAndUpload = mutableListOf<Pair<ExtractedDocPayload, String>>()

                for (doc in flattenedUploads) {
                    val cleanName = StaffDocsHelper.sanitizeFileName(doc.fileName)
                    if (!StaffDocsHelper.isSupportedLeaf(cleanName)) {
                        alerts.add("\"$cleanName\": Skipped unsupported file type")
                        continue
                    }
                    val hash = StaffDocsHelper.sha256Hex(doc.rawBytes)
                    if (hash in knownHashes) {
                        skippedDuplicates.add(cleanName)
                    } else {
                        knownHashes.add(hash)
                        docsToVerifyAndUpload.add(doc to hash)
                    }
                }

                // Optional re-OCR of existing Drive files when recheckAll=true
                val existingPayloads = mutableListOf<Pair<DriveItem, ExtractedDocPayload>>()
                if (recheckAll && existingDriveFiles.isNotEmpty()) {
                    var recheckBytes = 0L
                    for (item in existingDriveFiles) {
                        if (!StaffDocsHelper.isSupportedLeaf(item.name)) continue
                        if ((recheckBytes + item.sizeBytes) > StaffDocsHelper.MAX_BATCH_BYTES) {
                            alerts.add("\"${item.name}\" skipped from recheckAll (25 MB limit)")
                            continue
                        }
                        try {
                            val bytes = driveService.downloadFileBytes(item.id)
                            recheckBytes += bytes.size
                            val pass1 = KycDocumentVerifier.extractFilesAndTextPass1(listOf(item.name to bytes))
                            pass1.firstOrNull()?.let { existingPayloads.add(item to it) }
                        } catch (e: Exception) {
                            alerts.add("Recheck warning for \"${item.name}\": ${e.message}")
                        }
                    }
                }

                val allVerifyDocs = docsToVerifyAndUpload.map { it.first } + existingPayloads.map { it.second }
                val kycResult = if (allVerifyDocs.isNotEmpty()) {
                    KycDocumentVerifier.verifyDocumentsWithFallback(master, allVerifyDocs, alerts)
                } else {
                    null
                }

                val allAlerts = (kycResult?.alerts ?: alerts).distinct()
                val existingNamesLower = existingDriveFiles.map { it.name.lowercase() }.toMutableSet()
                val newlySavedNames = mutableListOf<String>()
                val uploadedAuditBatch = mutableListOf<Triple<DriveItem, String, List<String>>>()
                val nowStamp = StaffDocsHelper.nowIstDisplay()

                // Upload NEW non-duplicate docs to Drive before opening DB connection
                docsToVerifyAndUpload.forEachIndexed { idx, (doc, hash) ->
                    val desiredName = StaffDocsHelper.sanitizeFileName(doc.fileName)
                    val finalName = StaffDocsHelper.ensureUniqueFileName(desiredName, existingNamesLower)
                    val uploadedItem = driveService.uploadFile(folder.id, finalName, doc.mimeType, doc.rawBytes)
                    existingNamesLower.add(finalName.lowercase())
                    newlySavedNames.add(uploadedItem.name)

                    val cats = kycResult?.filesProcessed?.getOrNull(idx)?.matchedCategories.orEmpty()
                    uploadedAuditBatch.add(Triple(uploadedItem, hash, cats))
                }

                val offset = docsToVerifyAndUpload.size
                val categoryUpdates = existingPayloads.mapIndexedNotNull { idx, (driveItem, _) ->
                    val cats = kycResult?.filesProcessed?.getOrNull(offset + idx)?.matchedCategories.orEmpty()
                    if (cats.isNotEmpty()) driveItem.id to cats else null
                }

                val finalAuditRows = dbConnectionProvider().use { conn ->
                    uploadedAuditBatch.forEach { (item, hash, cats) ->
                        StaffDocsHelper.insertAuditRow(conn, info, item, hash, cats, source, nowStamp)
                    }
                    categoryUpdates.forEach { (driveFileId, cats) ->
                        StaffDocsHelper.updateAuditCategories(conn, info.adkrCode, driveFileId, cats)
                    }
                    StaffDocsHelper.loadAuditRows(conn, info.adkrCode)
                }

                val auditByDriveId = finalAuditRows.associateBy { it.driveFileId }
                val finalDriveFiles = driveService.listFilesInFolder(folder.id)
                    .filter { !it.name.equals(info.summaryFileName, ignoreCase = true) }

                val finalItems = finalDriveFiles.map { d ->
                    val audit = auditByDriveId[d.id]
                    StaffDocItem(
                        fileName = d.name,
                        viewUrl = d.viewUrl,
                        downloadUrl = d.downloadUrl,
                        sizeBytes = d.sizeBytes,
                        categories = audit?.categories.orEmpty(),
                        source = audit?.source.orEmpty(),
                        uploadedAt = audit?.uploadedAt.orEmpty()
                    )
                }

                val mergedStatus = StaffDocsHelper.buildMergedStatusMap(finalAuditRows, kycResult?.statusMap)
                val summaryText = StaffDocsHelper.buildSummaryText(
                    info = info,
                    empName = master.name,
                    folderUrl = folder.viewUrl,
                    items = finalItems,
                    statusMap = mergedStatus,
                    extractedData = kycResult?.extractedData.orEmpty(),
                    ocrDetails = kycResult?.filesProcessed.orEmpty(),
                    alerts = allAlerts
                )
                val summaryItem = driveService.upsertTextFile(folder.id, info.summaryFileName, summaryText)

                val masterMap = mapOf(
                    "aadhaar" to master.aadhaar.orEmpty(),
                    "pan" to master.pan.orEmpty(),
                    "accountNumber" to master.accountNumber.orEmpty(),
                    "ifscCode" to master.ifscCode.orEmpty(),
                    "voterCard" to master.voterCard.orEmpty(),
                    "drivingLicence" to master.drivingLicence.orEmpty(),
                    "dob" to master.dob.orEmpty()
                )
                val summaryHtml = StaffDocsHelper.buildComparisonHtml(
                    info = info,
                    empName = master.name,
                    folderUrl = folder.viewUrl,
                    summaryFileUrl = summaryItem.viewUrl,
                    items = finalItems,
                    masterMap = masterMap,
                    extractedMap = kycResult?.extractedData.orEmpty(),
                    statusMap = mergedStatus
                )

                StaffDocsResponse(
                    code = info.adkrCode,
                    employeeName = master.name,
                    folderName = info.folderName,
                    folderUrl = folder.viewUrl,
                    summaryFileUrl = summaryItem.viewUrl,
                    newlySaved = newlySavedNames,
                    skippedDuplicates = skippedDuplicates,
                    files = finalItems,
                    statusMap = mergedStatus,
                    masterData = masterMap,
                    extractedData = kycResult?.extractedData.orEmpty(),
                    verifiedSummary = mergedStatus.values.joinToString(", "),
                    alerts = allAlerts,
                    summaryText = summaryText,
                    summaryHtml = summaryHtml
                )
            }

            call.respond(HttpStatusCode.OK, response)
        } catch (e: IllegalArgumentException) {
            call.respond(HttpStatusCode.NotFound, mapOf("error" to (e.message ?: "Employee not found")))
        } catch (e: IllegalStateException) {
            call.respond(HttpStatusCode.BadRequest, mapOf("error" to (e.message ?: "Invalid request")))
        } catch (e: Exception) {
            e.printStackTrace()
            call.respond(HttpStatusCode.InternalServerError, mapOf("error" to (e.localizedMessage ?: "Staff docs upload failed")))
        }
    }

    // 2) COMMON LIST + AUDIT STATUS (Fast GET for JOB_4 & GautamKitor App)
    get("/api/staff-docs/{code}") {
        if (!StaffDocsHelper.isApiKeyValid(call.request.header("x-api-key"))) {
            return@get call.respond(HttpStatusCode.Unauthorized, mapOf("error" to "Invalid or missing x-api-key"))
        }

        val info = StaffDocsHelper.normalizeCode(call.parameters["code"].orEmpty())
            ?: return@get call.respond(HttpStatusCode.BadRequest, mapOf("error" to "Invalid ADKR code"))

        try {
            val result = withContext(Dispatchers.IO) {
                val (empName, auditRows) = dbConnectionProvider().use { conn ->
                    StaffDocsHelper.ensureAuditTable(conn)
                    val master = StaffDocsHelper.fetchMasterFlexible(conn, info)
                    (master?.name.orEmpty()) to StaffDocsHelper.loadAuditRows(conn, info.adkrCode)
                }

                val folder = driveService.findFolderExact(driveService.resolveRootFolderId(), info.folderName)
                val mergedStatus = StaffDocsHelper.buildMergedStatusMap(auditRows, null)

                if (folder == null) {
                    return@withContext StaffDocsListResponse(
                        code = info.adkrCode,
                        employeeName = empName,
                        folderName = info.folderName,
                        folderExists = false,
                        folderUrl = "",
                        totalFiles = 0,
                        files = emptyList(),
                        statusMap = mergedStatus,
                        verifiedSummary = mergedStatus.values.joinToString(", ")
                    )
                }

                val auditByDriveId = auditRows.associateBy { it.driveFileId }
                val items = driveService.listFilesInFolder(folder.id).map { d ->
                    val audit = auditByDriveId[d.id]
                    StaffDocItem(
                        fileName = d.name,
                        viewUrl = d.viewUrl,
                        downloadUrl = d.downloadUrl,
                        sizeBytes = d.sizeBytes,
                        categories = audit?.categories.orEmpty(),
                        source = audit?.source.orEmpty(),
                        uploadedAt = audit?.uploadedAt.orEmpty()
                    )
                }

                StaffDocsListResponse(
                    code = info.adkrCode,
                    employeeName = empName,
                    folderName = info.folderName,
                    folderExists = true,
                    folderUrl = folder.viewUrl,
                    totalFiles = items.size,
                    files = items,
                    statusMap = mergedStatus,
                    verifiedSummary = mergedStatus.values.joinToString(", ")
                )
            }

            call.respond(HttpStatusCode.OK, result)
        } catch (e: Exception) {
            e.printStackTrace()
            call.respond(HttpStatusCode.InternalServerError, mapOf("error" to (e.localizedMessage ?: "Failed to list staff docs")))
        }
    }
}