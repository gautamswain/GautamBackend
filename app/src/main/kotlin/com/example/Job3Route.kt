package com.example.routes

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.sql.Connection
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.zip.ZipInputStream

// ---------- Request / Response DTOs ----------

@Serializable
data class Job3StaffInfo(
    val digits: String,
    val code: String,
    val name: String,
    val dob: String = "",
    val fathersName: String = "",
    val pan: String = "",
    val aadhaar: String = "",      // Used internally for comparison only; never echoed unmasked
    val accountNo: String = "",
    val ifsc: String = ""
)

@Serializable
data class Job3IncomingAttachment(
    val index: Int,                // 1-based attachment number in email
    val fileName: String,
    val mimeType: String = "application/octet-stream",
    val sizeBytes: Int = 0,
    val sha256: String = "",
    val base64Data: String? = null // Required only for .zip files so Ktor can expand them
)

@Serializable
data class Job3PlanRequest(
    val subject: String = "",
    val latestReplyText: String = "",
    val attachments: List<Job3IncomingAttachment> = emptyList()
)

@Serializable
data class Job3ResolvedItem(
    val attNumber: Int,
    val fileName: String,
    val mimeType: String,
    val targetDigits: String,
    val adkrCode: String,
    val matchReason: String,
    val sha256: String,
    val fromZip: Boolean = false,
    val sourceZipName: String? = null,
    val base64Data: String? = null // Populated only when extracted from a ZIP
)

@Serializable
data class Job3PlanResponse(
    val forceFreshScan: Boolean,
    val resolvedItems: List<Job3ResolvedItem>,
    val unidentifiedLogs: List<String>,
    val staffMap: Map<String, Job3StaffInfo> // Returned with masked Aadhaar
)

@Serializable
data class Job3AuditFileInput(
    val fileName: String,
    val mimeType: String = "application/octet-stream",
    val sha256: String,
    val base64Data: String? = null // Send bytes only if you want Ktor OCR on new/changed files
)

@Serializable
data class Job3AuditRequest(
    val digits: String,
    val senderEmail: String = "",
    val forceFreshScan: Boolean = false,
    val files: List<Job3AuditFileInput> = emptyList()
)

@Serializable
data class Job3KycFlags(
    var pan: Boolean = false,
    var aadhaar: Boolean = false,
    var account: Boolean = false,
    var ifsc: Boolean = false,
    var matric: Boolean = false,
    var higherEdu: Boolean = false,
    var drivingLicence: Boolean = false,
    var policeVerification: Boolean = false
)

@Serializable
data class Job3ExtractedMasked(
    var pan: String? = null,
    var aadhaarMasked: String? = null,
    var accountNumber: String? = null,
    var ifscCode: String? = null
)

@Serializable
data class Job3FileOcrResult(
    val flags: Job3KycFlags = Job3KycFlags(),
    val pan: String? = null,
    val aadhaarRaw: String? = null,
    val accountNumber: String? = null,
    val ifscCode: String? = null,
    val alerts: List<String> = emptyList()
)

@Serializable
data class Job3AuditResponse(
    val digits: String,
    val code: String,
    val name: String,
    val totalFiles: Int,
    val fileNames: List<String>,
    val kyc: Job3KycFlags,
    val extractedData: Job3ExtractedMasked,
    val statusSummary: String,
    val compactSummary: String,
    val alerts: List<String>,
    val summaryFileText: String,
    val ocrCacheHits: Int,
    val ocrScannedCount: Int
)

// ---------- Internal Helpers ----------

private val job3Json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
private val istFormatter = DateTimeFormatter.ofPattern("dd-MM-yyyy hh:mm a")
    .withZone(ZoneId.of("Asia/Kolkata"))

private const val MAX_ZIP_ENTRIES = 30
private const val MAX_ENTRY_BYTES = 10L * 1024L * 1024L     // 10 MB per extracted file
private const val MAX_TOTAL_ZIP_BYTES = 25L * 1024L * 1024L // 25 MB total per ZIP

private fun sha256Hex(bytes: ByteArray): String {
    val md = MessageDigest.getInstance("SHA-256")
    return md.digest(bytes).joinToString("") { "%02x".format(it) }
}

private fun maskAadhaar(raw: String?): String? {
    if (raw.isNullOrBlank()) return null
    val digits = raw.filter { it.isDigit() }
    return if (digits.length >= 4) "XXXX-XXXX-${digits.takeLast(4)}" else "XXXX"
}

private fun guessMimeType(fileName: String): String = when (fileName.substringAfterLast('.', "").lowercase()) {
    "pdf" -> "application/pdf"
    "jpg", "jpeg" -> "image/jpeg"
    "png" -> "image/png"
    "webp" -> "image/webp"
    "txt" -> "text/plain"
    "xls" -> "application/vnd.ms-excel"
    "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
    else -> "application/octet-stream"
}

private fun isJunkZipEntry(rawName: String): Boolean {
    val norm = rawName.replace('\\', '/')
    val base = norm.substringAfterLast('/').trim()
    return base.isEmpty() ||
        norm.startsWith("__MACOSX/") ||
        base.startsWith("._") ||
        base.equals(".DS_Store", ignoreCase = true) ||
        base.equals("Thumbs.db", ignoreCase = true)
}

private data class ExpandedItem(
    val attNumber: Int,
    val fileName: String,
    val mimeType: String,
    val sha256: String,
    val fromZip: Boolean,
    val sourceZipName: String?,
    val base64Data: String?
)

private fun expandAttachments(
    incoming: List<Job3IncomingAttachment>,
    unidentifiedLogs: MutableList<String>
): List<ExpandedItem> {
    val out = mutableListOf<ExpandedItem>()

    for (att in incoming) {
        val lower = att.fileName.lowercase()
        val isZip = lower.endsWith(".zip") || att.mimeType.contains("zip", ignoreCase = true)

        if (!isZip || att.base64Data.isNullOrBlank()) {
            out += ExpandedItem(
                attNumber = att.index,
                fileName = att.fileName.trim(),
                mimeType = att.mimeType,
                sha256 = att.sha256,
                fromZip = false,
                sourceZipName = null,
                base64Data = null
            )
            continue
        }

        try {
            val zipBytes = Base64.getDecoder().decode(att.base64Data)
            var totalBytes = 0L
            var count = 0
            val buffer = ByteArray(8192)

            ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    if (entry.isDirectory || isJunkZipEntry(entry.name)) {
                        zis.closeEntry()
                        continue
                    }
                    count++
                    if (count > MAX_ZIP_ENTRIES) {
                        unidentifiedLogs += "ZIP \"${att.fileName}\": skipped entries after $MAX_ZIP_ENTRIES-file limit"
                        break
                    }

                    val safeName = entry.name.replace('\\', '/').substringAfterLast('/').trim()
                    val baos = ByteArrayOutputStream()
                    var entryBytes = 0L
                    var aborted = false

                    while (true) {
                        val read = zis.read(buffer)
                        if (read <= 0) break
                        entryBytes += read
                        totalBytes += read
                        if (entryBytes > MAX_ENTRY_BYTES || totalBytes > MAX_TOTAL_ZIP_BYTES) {
                            unidentifiedLogs += "ZIP \"${att.fileName}\" -> \"$safeName\": exceeded safe size limit"
                            aborted = true
                            break
                        }
                        baos.write(buffer, 0, read)
                    }
                    zis.closeEntry()
                    if (aborted) continue

                    val fileBytes = baos.toByteArray()
                    out += ExpandedItem(
                        attNumber = att.index,
                        fileName = safeName,
                        mimeType = guessMimeType(safeName),
                        sha256 = sha256Hex(fileBytes),
                        fromZip = true,
                        sourceZipName = att.fileName,
                        base64Data = Base64.getEncoder().encodeToString(fileBytes)
                    )
                }
            }
        } catch (e: Exception) {
            unidentifiedLogs += "ZIP \"${att.fileName}\": failed to extract (${e.message})"
        }
    }

    return out
}

private fun applyFilenameHeuristics(fileName: String, flags: Job3KycFlags) {
    val s = fileName.lowercase()
    if (Regex("""\bpan\b|pancard|pan_card""").containsMatchIn(s)) flags.pan = true
    if (Regex("""aadha?r|uidai|adhar""").containsMatchIn(s)) flags.aadhaar = true
    if (Regex("""passbook|cheque|cancel|bank|account|acct""").containsMatchIn(s)) flags.account = true
    if (Regex("""ifsc|passbook|cheque|cancel|bank""").containsMatchIn(s)) flags.ifsc = true
    if (Regex("""matric|10th|hsc|sslc|tenth""").containsMatchIn(s)) flags.matric = true
    if (Regex("""\+2|12th|hsc2|chse|inter|graduat|degree|b\.?a\b|b\.?sc\b|b\.?com\b|b\.?tech|m\.?a\b|m\.?sc|m\.?com|diploma""").containsMatchIn(s)) flags.higherEdu = true
    if (Regex("""\bdl\b|driv|licen[cs]e""").containsMatchIn(s)) flags.drivingLicence = true
    if (Regex("""police|pvc|character|verification""").containsMatchIn(s)) flags.policeVerification = true
}

private fun ensureAuditTables(conn: Connection) {
    conn.createStatement().use { stmt ->
        stmt.executeUpdate(
            """
            CREATE TABLE IF NOT EXISTS job3_file_audit (
                emp_code TEXT NOT NULL,
                sha256 TEXT NOT NULL,
                file_name TEXT NOT NULL,
                flags_json TEXT NOT NULL,
                extracted_masked_json TEXT NOT NULL,
                alerts_json TEXT NOT NULL,
                updated_at TEXT NOT NULL,
                PRIMARY KEY (emp_code, sha256)
            )
            """.trimIndent()
        )
    }
}

private fun loadCachedAudit(conn: Connection, empCode: String, sha256: String): Job3FileOcrResult? {
    val sql = "SELECT flags_json, extracted_masked_json, alerts_json FROM job3_file_audit WHERE emp_code = ? AND sha256 = ?"
    conn.prepareStatement(sql).use { ps ->
        ps.setString(1, empCode)
        ps.setString(2, sha256)
        ps.executeQuery().use { rs ->
            if (!rs.next()) return null
            val flags = job3Json.decodeFromString<Job3KycFlags>(rs.getString(1))
            val masked = job3Json.decodeFromString<Job3ExtractedMasked>(rs.getString(2))
            val alerts = job3Json.decodeFromString<List<String>>(rs.getString(3))
            return Job3FileOcrResult(
                flags = flags,
                pan = masked.pan,
                aadhaarRaw = masked.aadhaarMasked, // Already masked in cache
                accountNumber = masked.accountNumber,
                ifscCode = masked.ifscCode,
                alerts = alerts
            )
        }
    }
}

private fun saveCachedAudit(conn: Connection, empCode: String, sha256: String, fileName: String, result: Job3FileOcrResult) {
    val masked = Job3ExtractedMasked(
        pan = result.pan,
        aadhaarMasked = if (result.aadhaarRaw?.startsWith("XXXX") == true) result.aadhaarRaw else maskAadhaar(result.aadhaarRaw),
        accountNumber = result.accountNumber,
        ifscCode = result.ifscCode
    )
    val sql = """
        INSERT INTO job3_file_audit (emp_code, sha256, file_name, flags_json, extracted_masked_json, alerts_json, updated_at)
        VALUES (?, ?, ?, ?, ?, ?, ?)
        ON CONFLICT(emp_code, sha256) DO UPDATE SET
            file_name = excluded.file_name,
            flags_json = excluded.flags_json,
            extracted_masked_json = excluded.extracted_masked_json,
            alerts_json = excluded.alerts_json,
            updated_at = excluded.updated_at
    """.trimIndent()
    conn.prepareStatement(sql).use { ps ->
        ps.setString(1, empCode)
        ps.setString(2, sha256)
        ps.setString(3, fileName)
        ps.setString(4, job3Json.encodeToString(result.flags))
        ps.setString(5, job3Json.encodeToString(masked))
        ps.setString(6, job3Json.encodeToString(result.alerts))
        ps.setString(7, Instant.now().toString())
        ps.executeUpdate()
    }
}

// ---------- Ktor Route Registration ----------

/**
 * Plug into Application.module() with:
 * - getConnection: { TursoDatabaseService.getConnection() }
 * - lookupStaff:   adapter around TursoDatabaseService.getRecordByEmpId(...)
 * - runOcrOnFile:  optional adapter calling your existing KycVerificationRoute PDFBox/Tesseract + Gemini Flash helper
 */
fun Route.configureJob3Routes(
    getConnection: () -> Connection,
    lookupStaff: (digits: String) -> Job3StaffInfo?,
    runOcrOnFile: suspend (fileName: String, mimeType: String, bytes: ByteArray, staff: Job3StaffInfo) -> Job3FileOcrResult =
        { fileName, _, _, _ ->
            val f = Job3KycFlags()
            applyFilenameHeuristics(fileName, f)
            Job3FileOcrResult(flags = f)
        }
) {
    val apiSecret = System.getenv("API_SECRET")?.trim().orEmpty()

    suspend fun ApplicationCall.authorize(): Boolean {
        if (apiSecret.isEmpty()) {
            respond(HttpStatusCode.InternalServerError, mapOf("error" to "API_SECRET env var is not configured"))
            return false
        }
        val incomingKey = request.headers["x-api-key"]?.trim().orEmpty()
        if (incomingKey != apiSecret) {
            respond(HttpStatusCode.Unauthorized, mapOf("error" to "Invalid x-api-key"))
            return false
        }
        return true
    }

    route("/api/job3") {

        // 1) Expand ZIPs + parse instructions + compute SHA-256 + lookup MasterData in Turso
        post("/plan") {
            if (!call.authorize()) return@post

            val req = call.receive<Job3PlanRequest>()
            val combinedText = "${req.subject}\n${req.latestReplyText}"
            val forceFreshScan = Regex("""\b(?:rescan|recheck|fresh\s*scan)\b""", RegexOption.IGNORE_CASE)
                .containsMatchIn(combinedText)

            val unidentifiedLogs = mutableListOf<String>()
            val expanded = expandAttachments(req.attachments, unidentifiedLogs)

            val defaultStaffDigits = Regex("""save\s+to\s+adkr\s*(\d+)""", RegexOption.IGNORE_CASE)
                .find(combinedText)?.groupValues?.get(1)

            val filenameRegex = Regex("""(["']?)([^"',;:\n\r<>|]+?\.[a-z0-9]{2,5})\1\s*(?:to|->|:|=)\s*adkr\s*(\d+)""", RegexOption.IGNORE_CASE)
            val filenameToDigits = mutableMapOf<String, String>()
            filenameRegex.findAll(combinedText).forEach { m ->
                val rawName = m.groupValues[2].trim().lowercase()
                if (rawName.isNotEmpty()) filenameToDigits[rawName] = m.groupValues[3]
            }

            val indexRegex = Regex("""(?:attachment|att|file)\s*(\d+)\s*(?:to|->|:|=)\s*adkr\s*(\d+)""", RegexOption.IGNORE_CASE)
            val indexToDigits = mutableMapOf<Int, String>()
            indexRegex.findAll(combinedText).forEach { m ->
                val attIdx = m.groupValues[1].toIntOrNull()
                if (attIdx != null && attIdx >= 1) indexToDigits[attIdx] = m.groupValues[2]
            }

            val adkrInNameRegex = Regex("""adkr\s*(\d+)""", RegexOption.IGNORE_CASE)
            val resolvedItems = mutableListOf<Job3ResolvedItem>()
            val matchedFilenames = mutableSetOf<String>()
            val digitsSet = linkedSetOf<String>()

            for (item in expanded) {
                val fileLower = item.fileName.lowercase()
                val zipLower = item.sourceZipName?.lowercase().orEmpty()

                var targetDigits: String? = null
                var reason = ""

                if (defaultStaffDigits != null) {
                    targetDigits = defaultStaffDigits
                    reason = "matched via save to ADKR"
                }

                when {
                    filenameToDigits.containsKey(fileLower) -> {
                        targetDigits = filenameToDigits[fileLower]
                        matchedFilenames += fileLower
                        reason = "matched by filename instruction"
                    }
                    zipLower.isNotEmpty() && filenameToDigits.containsKey(zipLower) -> {
                        targetDigits = filenameToDigits[zipLower]
                        matchedFilenames += zipLower
                        reason = "matched via ZIP instruction (${item.sourceZipName})"
                    }
                }

                if (targetDigits == null) {
                    val selfMatch = adkrInNameRegex.find(item.fileName)
                        ?: item.sourceZipName?.let { adkrInNameRegex.find(it) }
                    if (selfMatch != null) {
                        targetDigits = selfMatch.groupValues[1]
                        reason = if (item.sourceZipName != null) {
                            "matched by ADKR code in ZIP (${item.sourceZipName})"
                        } else {
                            "matched by ADKR code in filename"
                        }
                    }
                }

                if (targetDigits == null && indexToDigits.containsKey(item.attNumber)) {
                    targetDigits = indexToDigits[item.attNumber]
                    reason = "matched as attachment #${item.attNumber}"
                }

                if (targetDigits == null) {
                    unidentifiedLogs += "Attachment ${item.attNumber} (\"${item.fileName}\"): Not identified"
                    continue
                }

                digitsSet += targetDigits
                resolvedItems += Job3ResolvedItem(
                    attNumber = item.attNumber,
                    fileName = item.fileName,
                    mimeType = item.mimeType,
                    targetDigits = targetDigits,
                    adkrCode = "ADKR$targetDigits",
                    matchReason = reason,
                    sha256 = item.sha256,
                    fromZip = item.fromZip,
                    sourceZipName = item.sourceZipName,
                    base64Data = item.base64Data
                )
            }

            filenameToDigits.forEach { (reqName, d) ->
                if (!matchedFilenames.contains(reqName)) {
                    unidentifiedLogs += "\"$reqName\" (for ADKR$d): File not found among attachments"
                }
            }
            indexToDigits.forEach { (reqIdx, d) ->
                if (reqIdx > req.attachments.size) {
                    unidentifiedLogs += "Attachment $reqIdx (for ADKR$d): Not present (only ${req.attachments.size} attachment(s) in email)"
                }
            }

            // Turso MasterData lookup (strip raw Aadhaar before returning to caller)
            val staffMap = mutableMapOf<String, Job3StaffInfo>()
            for (d in digitsSet) {
                val found = lookupStaff(d) ?: Job3StaffInfo(digits = d, code = "ADKR$d", name = "ADKR$d")
                staffMap[d] = found.copy(aadhaar = maskAadhaar(found.aadhaar).orEmpty())
            }

            call.respond(
                Job3PlanResponse(
                    forceFreshScan = forceFreshScan,
                    resolvedItems = resolvedItems,
                    unidentifiedLogs = unidentifiedLogs,
                    staffMap = staffMap
                )
            )
        }

        // 2) Cached OCR audit + MasterData cross-check + masked summaryXXXX.txt generator
        post("/audit") {
            if (!call.authorize()) return@post

            val req = call.receive<Job3AuditRequest>()
            val digits = req.digits.filter { it.isDigit() }
            if (digits.isEmpty()) {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "digits is required"))
                return@post
            }

            val staff = lookupStaff(digits) ?: Job3StaffInfo(
                digits = digits,
                code = "ADKR$digits",
                name = "ADKR$digits"
            )

            val combinedFlags = Job3KycFlags()
            val combinedExtracted = Job3ExtractedMasked()
            val alerts = mutableListOf<String>()
            var cacheHits = 0
            var ocrScanned = 0

            getConnection().use { conn ->
                ensureAuditTables(conn)

                for (file in req.files) {
                    var fileResult: Job3FileOcrResult? = null

                    if (!req.forceFreshScan && file.sha256.isNotBlank()) {
                        fileResult = loadCachedAudit(conn, staff.code, file.sha256)
                        if (fileResult != null) cacheHits++
                    }

                    if (fileResult == null) {
                        val bytes = file.base64Data?.let {
                            try { Base64.getDecoder().decode(it) } catch (_: Exception) { null }
                        }
                        fileResult = if (bytes != null && bytes.isNotEmpty()) {
                            ocrScanned++
                            runOcrOnFile(file.fileName, file.mimeType, bytes, staff)
                        } else {
                            val f = Job3KycFlags()
                            applyFilenameHeuristics(file.fileName, f)
                            Job3FileOcrResult(flags = f)
                        }

                        if (file.sha256.isNotBlank() && bytes != null) {
                            saveCachedAudit(conn, staff.code, file.sha256, file.fileName, fileResult)
                        }
                    }

                    // Merge flags (always also apply filename check so nothing obvious is missed)
                    applyFilenameHeuristics(file.fileName, fileResult.flags)
                    if (fileResult.flags.pan) combinedFlags.pan = true
                    if (fileResult.flags.aadhaar) combinedFlags.aadhaar = true
                    if (fileResult.flags.account) combinedFlags.account = true
                    if (fileResult.flags.ifsc) combinedFlags.ifsc = true
                    if (fileResult.flags.matric) combinedFlags.matric = true
                    if (fileResult.flags.higherEdu) combinedFlags.higherEdu = true
                    if (fileResult.flags.drivingLicence) combinedFlags.drivingLicence = true
                    if (fileResult.flags.policeVerification) combinedFlags.policeVerification = true

                    if (combinedExtracted.pan == null && !fileResult.pan.isNullOrBlank()) {
                        combinedExtracted.pan = fileResult.pan.trim().uppercase()
                    }
                    if (combinedExtracted.aadhaarMasked == null && !fileResult.aadhaarRaw.isNullOrBlank()) {
                        combinedExtracted.aadhaarMasked = if (fileResult.aadhaarRaw.startsWith("XXXX")) {
                            fileResult.aadhaarRaw
                        } else {
                            maskAadhaar(fileResult.aadhaarRaw)
                        }
                    }
                    if (combinedExtracted.accountNumber == null && !fileResult.accountNumber.isNullOrBlank()) {
                        combinedExtracted.accountNumber = fileResult.accountNumber.trim()
                    }
                    if (combinedExtracted.ifscCode == null && !fileResult.ifscCode.isNullOrBlank()) {
                        combinedExtracted.ifscCode = fileResult.ifscCode.trim().uppercase()
                    }

                    alerts.addAll(fileResult.alerts)
                }
            }

            // Cross-check extracted PAN / IFSC / Account against Turso MasterData
            if (staff.pan.isNotBlank() && combinedExtracted.pan != null &&
                !staff.pan.equals(combinedExtracted.pan, ignoreCase = true)
            ) {
                alerts += "PAN mismatch: document=${combinedExtracted.pan} vs MasterData=${staff.pan}"
            }
            if (staff.ifsc.isNotBlank() && combinedExtracted.ifscCode != null &&
                !staff.ifsc.equals(combinedExtracted.ifscCode, ignoreCase = true)
            ) {
                alerts += "IFSC mismatch: document=${combinedExtracted.ifscCode} vs MasterData=${staff.ifsc}"
            }
            if (staff.accountNo.isNotBlank() && combinedExtracted.accountNumber != null &&
                staff.accountNo.filter { it.isDigit() } != combinedExtracted.accountNumber!!.filter { it.isDigit() }
            ) {
                alerts += "Account number mismatch vs MasterData"
            }

            val checks = listOf(
                combinedFlags.pan to "PAN",
                combinedFlags.aadhaar to "Aadhaar",
                combinedFlags.account to "Account",
                combinedFlags.ifsc to "IFSC",
                combinedFlags.matric to "Matric Certificate",
                combinedFlags.higherEdu to "+2 / Graduation",
                combinedFlags.drivingLicence to "Driving Licence",
                combinedFlags.policeVerification to "Police Verification"
            )
            val available = checks.filter { it.first }.map { "${it.second} is available" }
            val missing = checks.filter { !it.first }.map { "${it.second} missing" }
            val statusSummary = (available + missing).joinToString(", ")
            val compactSummary = "${staff.name} (${staff.code}) Document - $statusSummary"

            val extractedParts = buildList {
                combinedExtracted.pan?.let { add("PAN: $it") }
                combinedExtracted.aadhaarMasked?.let { add("Aadhaar: $it") }
                combinedExtracted.accountNumber?.let { add("Account: $it") }
                combinedExtracted.ifscCode?.let { add("IFSC: $it") }
            }

            val nowIst = istFormatter.format(Instant.now())
            val summaryFileText = buildString {
                appendLine("Staff: ${staff.name} (${staff.code})")
                appendLine("Folder: FILE$digits (${req.files.size} file(s))")
                appendLine("Updated (IST): $nowIst")
                if (req.senderEmail.isNotBlank()) appendLine("Triggered By: ${req.senderEmail}")
                appendLine("Status Summary: $statusSummary")
                if (extractedParts.isNotEmpty()) appendLine("Extracted KYC: ${extractedParts.joinToString(" | ")}")
                appendLine("Files: ${req.files.joinToString(", ") { it.fileName }}")
                if (alerts.isNotEmpty()) {
                    appendLine("Alerts:")
                    alerts.distinct().forEach { appendLine("- $it") }
                }
            }

            call.respond(
                Job3AuditResponse(
                    digits = digits,
                    code = staff.code,
                    name = staff.name,
                    totalFiles = req.files.size,
                    fileNames = req.files.map { it.fileName },
                    kyc = combinedFlags,
                    extractedData = combinedExtracted,
                    statusSummary = statusSummary,
                    compactSummary = compactSummary,
                    alerts = alerts.distinct(),
                    summaryFileText = summaryFileText,
                    ocrCacheHits = cacheHits,
                    ocrScannedCount = ocrScanned
                )
            )
        }
    }
}