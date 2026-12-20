package com.example

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.sql.Connection
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64

@Serializable
data class RawDocProcessRequest(
    val fileId: String,
    val fileName: String,
    val rawFolderId: String,
    val moveAndClean: Boolean = true,
    val overrideCode: String = "" // Optional manual MatchedCode from sheet
)

@Serializable
data class RawDocUploadRequest(
    val fileName: String,
    val mimeType: String = "application/octet-stream",
    val fileContentBase64: String,
    val rawFolderId: String,
    val sender: String = "",
    val moveAndClean: Boolean = true,
    val overrideCode: String = "" // Optional manual MatchedCode
)

@Serializable
data class RawDocProcessResponse(
    val status: String,           // COMPLETED | UNMATCHED | NEEDS_REVIEW | ERROR
    val savedFileId: String = "",
    val docType: String = "",
    val matchedCode: String = "",
    val matchedName: String = "",
    val kycResult: String = "",
    val targetFolderUrl: String = "",
    val summaryNote: String = "",
    val errorMessage: String = ""
)

@Serializable
data class SplitPdfRequest(
    val fileName: String,
    val fileContentBase64: String,
    val pagesPerChunk: Int = 2
)

@Serializable
data class SplitPdfPart(
    val fileName: String,
    val fileContentBase64: String
)

@Serializable
data class SplitPdfResponse(
    val status: String,
    val totalParts: Int,
    val parts: List<SplitPdfPart>,
    val errorMessage: String? = null
)

/**
 * Minimal Drive interface — plug in your existing Google Drive helper methods here.
 */
interface RawDocDriveBridge {
    fun downloadFileBytes(fileId: String): ByteArray
    fun saveFileToFolder(folderId: String, fileName: String, mimeType: String, bytes: ByteArray): String // returns new fileId
    fun getOrCreateStaffFolder(empCode: String, empName: String): Pair<String, String> // (folderId, folderUrl)
    fun moveFileToFolder(fileId: String, fromParentId: String, toParentId: String, newName: String)
    fun appendTextFile(folderId: String, fileName: String, contentToAppend: String)
}

/**
 * Extracts a 12-digit Aadhaar number from OCR text (spaces/hyphens stripped).
 */
private fun extractAadhaar(text: String): String {
    val regex = Regex("""\b[2-9]\d{3}[\s\-]?\d{4}[\s\-]?\d{4}\b""")
    val match = regex.find(text) ?: return ""
    return match.value.replace(Regex("""\D"""), "")
}

/**
 * Searches Turso MasterData using exact identifiers first (PAN, Bank Account, ADKR code, Aadhaar),
 * stripping Excel text formatting characters (=, ", spaces, hyphens).
 */
private fun findMasterMatchesByExtractedData(
    conn: Connection,
    pan: String,
    accountNo: String,
    aadhaar: String,
    rawText: String
): List<KycMasterRecord> {
    val matches = mutableListOf<KycMasterRecord>()

    fun queryOne(sql: String, param: String): KycMasterRecord? {
        if (param.isBlank()) return null
        conn.prepareStatement(sql).use { stmt ->
            stmt.setString(1, param)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) return null
                fun col(vararg names: String): String {
                    for (n in names) {
                        try {
                            val v = rs.getString(n)
                            if (!v.isNullOrBlank()) return v.trim()
                        } catch (_: Exception) {}
                    }
                    return ""
                }
                return KycMasterRecord(
                    code = col("code_2", "Code_2", "a3").uppercase(),
                    name = col("employee_name_3", "a4"),
                    dob = col("dob_6", "a7"),
                    fathersName = col("fathers_name_4", "a5"),
                    aadhaar = col("aadhar_card_no_16", "a17").replace(Regex("\\D"), ""),
                    pan = col("pan_card_no_17", "a18").uppercase().replace(Regex("[^A-Z0-9]"), ""),
                    drivingLicence = col("driving_18", "a19").uppercase().replace(Regex("[^A-Z0-9]"), ""),
                    accountNo = col("bank_account_number_20", "a21").replace(Regex("\\D"), ""),
                    ifsc = col("ifsc_code_bank_branch_name_21", "a22").uppercase()
                )
            }
        }
    }

    // Priority 1: Exact PAN match (strips spaces, hyphens, =, and quotes)
    if (pan.length == 10) {
        queryOne(
            """SELECT * FROM MasterData 
               WHERE UPPER(REPLACE(REPLACE(REPLACE(REPLACE(COALESCE(pan_card_no_17, ''), ' ', ''), '-', ''), '=', ''), '"', '')) = UPPER(TRIM(?)) 
               LIMIT 1""",
            pan
        )?.let { matches.add(it) }
    }

    // Priority 2: Exact Bank Account match (strips spaces, hyphens, =, and quotes)
    if (matches.isEmpty() && accountNo.length >= 9) {
        queryOne(
            """SELECT * FROM MasterData 
               WHERE REPLACE(REPLACE(REPLACE(REPLACE(COALESCE(bank_account_number_20, ''), ' ', ''), '-', ''), '=', ''), '"', '') = ? 
               LIMIT 1""",
            accountNo
        )?.let { matches.add(it) }
    }

    // Priority 3: Explicit Employee Code (ADKRxxxx) present in OCR text
    if (matches.isEmpty()) {
        val codeMatch = Regex("\\bADKR\\d{3,6}\\b", RegexOption.IGNORE_CASE).find(rawText)
        if (codeMatch != null) {
            KycDocumentVerifier.fetchMasterRecord(conn, codeMatch.value.uppercase())?.let { matches.add(it) }
        }
    }

    // Priority 4: Exact 12-digit Aadhaar match (strips spaces, hyphens, =, and quotes)
    if (matches.isEmpty() && aadhaar.length == 12) {
        queryOne(
            """SELECT * FROM MasterData 
               WHERE REPLACE(REPLACE(REPLACE(REPLACE(COALESCE(aadhar_card_no_16, ''), ' ', ''), '-', ''), '=', ''), '"', '') = ? 
               LIMIT 1""",
            aadhaar
        )?.let { matches.add(it) }
    }

    return matches.distinctBy { it.code }
}

/**
 * Shared processor used by both /api/rawdocs/process and /api/rawdocs/upload-and-process.
 */
private fun classifyMatchAndFileDocument(
    fileId: String,
    fileName: String,
    fileBytes: ByteArray,
    rawFolderId: String,
    moveAndClean: Boolean,
    overrideCode: String = "",
    dbConnectionProvider: () -> Connection,
    driveBridge: RawDocDriveBridge,
    istFmt: DateTimeFormatter
): RawDocProcessResponse {
    // 1. Reuse KycDocumentVerifier Pass 1 OCR (PDFBox / Tesseract / DOCX-XML)
    val docs = KycDocumentVerifier.extractFilesAndTextPass1(listOf(fileName to fileBytes))

    // 2. Initial identifier extraction using a dummy master so Gemini Flash fallback can run too
    val dummyMaster = KycMasterRecord(
        code = "RAW",
        name = "",
        dob = "",
        fathersName = "",
        aadhaar = "",
        pan = "",
        drivingLicence = "",
        accountNo = "",
        ifsc = ""
    )
    val initialScan = KycDocumentVerifier.verifyDocumentsWithFallback(dummyMaster, docs)
    val extractedPan = initialScan.extractedData["pan"].orEmpty()
    val extractedAcc = initialScan.extractedData["accountNumber"].orEmpty()
    val combinedText = docs.joinToString("\n") { it.extractedText }
    val extractedAadhaar = initialScan.extractedData["aadhaar"]
        ?.replace(Regex("\\D"), "")
        ?.takeIf { it.length == 12 }
        ?: extractAadhaar(combinedText)

    val detectedCategories = initialScan.filesProcessed
        .flatMap { it.matchedCategories }
        .distinct()
        .joinToString(", ")
        .ifBlank { "Document" }

    // 3. Match against Turso MasterData (manual overrideCode takes priority)
    val matches = dbConnectionProvider().use { conn ->
        if (overrideCode.isNotBlank()) {
            listOfNotNull(KycDocumentVerifier.fetchMasterRecord(conn, overrideCode.trim().uppercase()))
        } else {
            findMasterMatchesByExtractedData(conn, extractedPan, extractedAcc, extractedAadhaar, combinedText)
        }
    }

    return when {
        matches.isEmpty() -> RawDocProcessResponse(
            status = "UNMATCHED",
            savedFileId = fileId,
            docType = detectedCategories,
            summaryNote = if (overrideCode.isNotBlank()) {
                "Saved in rawdocument (ID: $fileId). Manual overrideCode '$overrideCode' not found in MasterData."
            } else {
                "Saved in rawdocument (ID: $fileId). No MasterData match (PAN='$extractedPan', Acc='$extractedAcc', AadhaarDetected=${extractedAadhaar.length == 12})"
            }
        )

        matches.size > 1 -> RawDocProcessResponse(
            status = "NEEDS_REVIEW",
            savedFileId = fileId,
            docType = detectedCategories,
            summaryNote = "Saved in rawdocument (ID: $fileId). Multiple matches: ${matches.joinToString { "${it.code} (${it.name})" }}"
        )

        else -> {
            val emp = matches.first()

            // 4. Re-run KycDocumentVerifier against the ACTUAL matched MasterData record
            val finalKyc = KycDocumentVerifier.verifyDocumentsWithFallback(emp, docs)
            val docTypes = finalKyc.filesProcessed
                .flatMap { it.matchedCategories }
                .distinct()
                .joinToString(", ")
                .ifBlank { detectedCategories }

            // 5. Move & Clean out of rawdocument into staff folder
            val (folderId, folderUrl) = driveBridge.getOrCreateStaffFolder(emp.code, emp.name)
            val newFileName = "${emp.code}_$fileName"
            if (moveAndClean) {
                driveBridge.moveFileToFolder(
                    fileId = fileId,
                    fromParentId = rawFolderId,
                    toParentId = folderId,
                    newName = newFileName
                )
            }

            // 6. Append KYC summary to <CODE>_Document_Summary.txt
            val stamp = ZonedDateTime.now(ZoneId.of("Asia/Kolkata")).format(istFmt)
            val summaryLine = buildString {
                appendLine("[$stamp] $docTypes | File: $newFileName")
                appendLine("  KYC Summary: ${finalKyc.verifiedSummary}")
                if (finalKyc.alerts.isNotEmpty()) {
                    appendLine("  Alerts: ${finalKyc.alerts.joinToString(" | ")}")
                }
                appendLine()
            }
            driveBridge.appendTextFile(
                folderId = folderId,
                fileName = "${emp.code}_Document_Summary.txt",
                contentToAppend = summaryLine
            )

            RawDocProcessResponse(
                status = "COMPLETED",
                savedFileId = fileId,
                docType = docTypes,
                matchedCode = emp.code,
                matchedName = emp.name,
                kycResult = finalKyc.verifiedSummary,
                targetFolderUrl = folderUrl,
                summaryNote = "Moved to staff folder & updated ${emp.code}_Document_Summary.txt"
            )
        }
    }
}

fun Route.rawDocRoutes(
    dbConnectionProvider: () -> Connection,
    driveBridge: RawDocDriveBridge
) {
    val istFmt = DateTimeFormatter.ofPattern("dd-MM-yyyy HH:mm:ss")

    // Endpoint 1: Process an existing file already in rawdocument
    post("/api/rawdocs/process") {
        val expectedKey = System.getenv("STAFF_DOCS_API_KEY")?.trim().orEmpty()
        val providedKey = call.request.headers["x-api-key"]?.trim().orEmpty()
        if (expectedKey.isNotBlank() && providedKey != expectedKey) {
            return@post call.respond(
                HttpStatusCode.Unauthorized,
                RawDocProcessResponse(status = "ERROR", errorMessage = "Invalid API key")
            )
        }

        val req = call.receive<RawDocProcessRequest>()

        val response = withContext(Dispatchers.IO) {
            try {
                val fileBytes = driveBridge.downloadFileBytes(req.fileId)
                classifyMatchAndFileDocument(
                    fileId = req.fileId,
                    fileName = req.fileName,
                    fileBytes = fileBytes,
                    rawFolderId = req.rawFolderId,
                    moveAndClean = req.moveAndClean,
                    overrideCode = req.overrideCode,
                    dbConnectionProvider = dbConnectionProvider,
                    driveBridge = driveBridge,
                    istFmt = istFmt
                )
            } catch (t: Throwable) {
                RawDocProcessResponse(
                    status = "ERROR",
                    errorMessage = "${t::class.simpleName}: ${t.localizedMessage ?: "RawDoc processing failed"}"
                )
            }
        }

        call.respond(HttpStatusCode.OK, response)
    }

    // Endpoint 2: Direct Base64 upload from Apps Script (Ktor saves to rawdocument itself)
    post("/api/rawdocs/upload-and-process") {
        val expectedKey = System.getenv("STAFF_DOCS_API_KEY")?.trim().orEmpty()
        val providedKey = call.request.headers["x-api-key"]?.trim().orEmpty()
        if (expectedKey.isNotBlank() && providedKey != expectedKey) {
            return@post call.respond(
                HttpStatusCode.Unauthorized,
                RawDocProcessResponse(status = "ERROR", errorMessage = "Invalid API key")
            )
        }

        val req = call.receive<RawDocUploadRequest>()

        val response = withContext(Dispatchers.IO) {
            try {
                val fileBytes = Base64.getDecoder().decode(req.fileContentBase64)
                val savedFileId = driveBridge.saveFileToFolder(
                    folderId = req.rawFolderId,
                    fileName = req.fileName,
                    mimeType = req.mimeType,
                    bytes = fileBytes
                )
                classifyMatchAndFileDocument(
                    fileId = savedFileId,
                    fileName = req.fileName,
                    fileBytes = fileBytes,
                    rawFolderId = req.rawFolderId,
                    moveAndClean = req.moveAndClean,
                    overrideCode = req.overrideCode,
                    dbConnectionProvider = dbConnectionProvider,
                    driveBridge = driveBridge,
                    istFmt = istFmt
                )
            } catch (t: Throwable) {
                RawDocProcessResponse(
                    status = "ERROR",
                    errorMessage = "${t::class.simpleName}: ${t.localizedMessage ?: "RawDoc upload & processing failed"}"
                )
            }
        }

        call.respond(HttpStatusCode.OK, response)
    }

    // Endpoint 3: Lightweight PDF Splitter (no image rendering, safe for 512 MB RAM)
    post("/api/rawdocs/split-and-save") {
        val expectedKey = System.getenv("STAFF_DOCS_API_KEY")?.trim().orEmpty()
        val providedKey = call.request.headers["x-api-key"]?.trim().orEmpty()
        if (expectedKey.isNotBlank() && providedKey != expectedKey) {
            return@post call.respond(
                HttpStatusCode.Unauthorized,
                SplitPdfResponse(
                    status = "ERROR",
                    totalParts = 0,
                    parts = emptyList(),
                    errorMessage = "Invalid API key"
                )
            )
        }

        try {
            val req = call.receive<SplitPdfRequest>()
            val rawBytes = Base64.getDecoder().decode(req.fileContentBase64)
            val isPdf = req.fileName.lowercase().endsWith(".pdf")

            // If not PDF or <= 500 KB, return as-is without splitting
            if (!isPdf || rawBytes.size <= 512 * 1024) {
                return@post call.respond(
                    HttpStatusCode.OK,
                    SplitPdfResponse(
                        status = "OK",
                        totalParts = 1,
                        parts = listOf(SplitPdfPart(req.fileName, req.fileContentBase64))
                    )
                )
            }

            val chunks = KycDocumentVerifier.splitPdfIntoChunks(
                originalName = req.fileName,
                pdfBytes = rawBytes,
                pagesPerChunk = req.pagesPerChunk
            )

            val responseParts = chunks.map { (partName, partBytes) ->
                SplitPdfPart(
                    fileName = partName,
                    fileContentBase64 = Base64.getEncoder().encodeToString(partBytes)
                )
            }

            call.respond(
                HttpStatusCode.OK,
                SplitPdfResponse(
                    status = "OK",
                    totalParts = responseParts.size,
                    parts = responseParts
                )
            )
        } catch (t: Throwable) {
            call.respond(
                HttpStatusCode.OK,
                SplitPdfResponse(
                    status = "ERROR",
                    totalParts = 0,
                    parts = emptyList(),
                    errorMessage = "${t::class.simpleName}: ${t.localizedMessage}"
                )
            )
        }
    }
}

fun Route.configureRawDocRoutes(driveService: GoogleDriveService) {
    val rawDocDriveBridge = object : RawDocDriveBridge {
        override fun downloadFileBytes(fileId: String): ByteArray {
            return driveService.downloadFileBytes(fileId)
        }

        override fun saveFileToFolder(
            folderId: String,
            fileName: String,
            mimeType: String,
            bytes: ByteArray
        ): String {
            return driveService.uploadFile(folderId, fileName, mimeType, bytes).id
        }

        override fun getOrCreateStaffFolder(empCode: String, empName: String): Pair<String, String> {
            val rootId = driveService.resolveRootFolderId()
            val folderName = "${empCode.uppercase()} - $empName"
            val folder = driveService.findOrCreateFolderExact(rootId, folderName)
            return folder.id to folder.viewUrl
        }

        override fun moveFileToFolder(
            fileId: String,
            fromParentId: String,
            toParentId: String,
            newName: String
        ) {
            driveService.moveAndRenameFile(fileId, fromParentId, toParentId, newName)
        }

        override fun appendTextFile(
            folderId: String,
            fileName: String,
            contentToAppend: String
        ) {
            val existingText = try {
                val existingFile = driveService.listFilesInFolder(folderId)
                    .firstOrNull { it.name.equals(fileName, ignoreCase = true) }
                if (existingFile != null) {
                    driveService.downloadFileBytes(existingFile.id).toString(Charsets.UTF_8)
                } else {
                    ""
                }
            } catch (_: Exception) {
                ""
            }

            val updatedText = if (existingText.isBlank()) {
                contentToAppend
            } else {
                existingText.trimEnd() + "\n" + contentToAppend
            }

            driveService.upsertTextFile(folderId, fileName, updatedText)
        }
    }

    rawDocRoutes(
        dbConnectionProvider = {
            TursoDatabaseService.getConnection()
                ?: throw IllegalStateException("DB connection failed")
        },
        driveBridge = rawDocDriveBridge
    )
}