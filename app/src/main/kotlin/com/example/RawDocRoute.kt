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

@Serializable
data class RawDocProcessRequest(
    val fileId: String,
    val fileName: String,
    val rawFolderId: String,
    val moveAndClean: Boolean = true
)

@Serializable
data class RawDocProcessResponse(
    val status: String,           // COMPLETED | UNMATCHED | NEEDS_REVIEW | ERROR
    val docType: String = "",
    val matchedCode: String = "",
    val matchedName: String = "",
    val kycResult: String = "",
    val targetFolderUrl: String = "",
    val summaryNote: String = "",
    val errorMessage: String = ""
)

/**
 * Minimal Drive interface — plug in your existing Google Drive helper methods here.
 */
interface RawDocDriveBridge {
    fun downloadFileBytes(fileId: String): ByteArray
    fun getOrCreateStaffFolder(empCode: String, empName: String): Pair<String, String> // (folderId, folderUrl)
    fun moveFileToFolder(fileId: String, fromParentId: String, toParentId: String, newName: String)
    fun appendTextFile(folderId: String, fileName: String, contentToAppend: String)
}

/**
 * Searches Turso MasterData using exact identifiers first (PAN, 12-digit ID, Bank Account),
 * then falls back to Name match.
 */
private fun findMasterMatchesByExtractedData(
    conn: Connection,
    pan: String,
    accountNo: String,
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
                    code = col("Code_2", "a3").uppercase(),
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

    // Priority 1: Exact PAN match
    if (pan.length == 10) {
        queryOne(
            """SELECT * FROM MasterData WHERE UPPER(TRIM(COALESCE(pan_card_no_17, ''))) = UPPER(TRIM(?)) LIMIT 1""",
            pan
        )?.let { matches.add(it) }
    }

    // Priority 2: Exact Bank Account match
    if (matches.isEmpty() && accountNo.length >= 9) {
        queryOne(
            """SELECT * FROM MasterData WHERE REPLACE(COALESCE(bank_account_number_20, ''), ' ', '') = ? LIMIT 1""",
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

    return matches.distinctBy { it.code }
}

fun Route.rawDocRoutes(
    dbConnectionProvider: () -> Connection,
    driveBridge: RawDocDriveBridge
) {
    val istFmt = DateTimeFormatter.ofPattern("dd-MM-yyyy HH:mm:ss")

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
                // 1. Download file from rawdocument Drive folder
                val fileBytes = driveBridge.downloadFileBytes(req.fileId)

                // 2. Reuse KycDocumentVerifier Pass 1 OCR (PDFBox / Tesseract / DOCX-XML)
                val docs = KycDocumentVerifier.extractFilesAndTextPass1(listOf(req.fileName to fileBytes))

                // 3. Initial identifier extraction using a dummy master so Gemini Flash fallback can run too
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
                val detectedCategories = initialScan.filesProcessed
                    .flatMap { it.matchedCategories }
                    .distinct()
                    .joinToString(", ")
                    .ifBlank { "Document" }

                // 4. Match against Turso MasterData
                val matches = dbConnectionProvider().use { conn ->
                    findMasterMatchesByExtractedData(conn, extractedPan, extractedAcc, combinedText)
                }

                when {
                    matches.isEmpty() -> RawDocProcessResponse(
                        status = "UNMATCHED",
                        docType = detectedCategories,
                        summaryNote = "No MasterData match found (PAN='$extractedPan', Acc='$extractedAcc')"
                    )

                    matches.size > 1 -> RawDocProcessResponse(
                        status = "NEEDS_REVIEW",
                        docType = detectedCategories,
                        summaryNote = "Multiple matches: ${matches.joinToString { "${it.code} (${it.name})" }}"
                    )

                    else -> {
                        val emp = matches.first()

                        // 5. Re-run KycDocumentVerifier against the ACTUAL matched MasterData record
                        val finalKyc = KycDocumentVerifier.verifyDocumentsWithFallback(emp, docs)
                        val docTypes = finalKyc.filesProcessed
                            .flatMap { it.matchedCategories }
                            .distinct()
                            .joinToString(", ")
                            .ifBlank { detectedCategories }

                        // 6. Move & Clean out of rawdocument into staff folder
                        val (folderId, folderUrl) = driveBridge.getOrCreateStaffFolder(emp.code, emp.name)
                        val newFileName = "${emp.code}_${req.fileName}"
                        if (req.moveAndClean) {
                            driveBridge.moveFileToFolder(
                                fileId = req.fileId,
                                fromParentId = req.rawFolderId,
                                toParentId = folderId,
                                newName = newFileName
                            )
                        }

                        // 7. Append KYC summary to <CODE>_Document_Summary.txt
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
                            docType = docTypes,
                            matchedCode = emp.code,
                            matchedName = emp.name,
                            kycResult = finalKyc.verifiedSummary,
                            targetFolderUrl = folderUrl,
                            summaryNote = "Moved to staff folder & updated ${emp.code}_Document_Summary.txt"
                        )
                    }
                }
            } catch (e: Exception) {
                RawDocProcessResponse(
                    status = "ERROR",
                    errorMessage = e.localizedMessage ?: "RawDoc processing failed"
                )
            }
        }

        call.respond(HttpStatusCode.OK, response)
    }
}


fun Route.configureRawDocRoutes(driveService: GoogleDriveService) {
    val rawDocDriveBridge = object : RawDocDriveBridge {
        override fun downloadFileBytes(fileId: String): ByteArray {
            val (_, _, bytes) = GoogleDriveReportService.downloadStaffFile(fileId)
            return bytes
        }

        override fun getOrCreateStaffFolder(empCode: String, empName: String): Pair<String, String> {
            val folderName = "${empCode.uppercase()} - $empName"
            val folderId = driveService.getOrCreateFolder(folderName)
            val folderUrl = "https://drive.google.com/drive/folders/$folderId"
            return folderId to folderUrl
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
            driveService.appendTextFileInFolder(folderId, fileName, contentToAppend)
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