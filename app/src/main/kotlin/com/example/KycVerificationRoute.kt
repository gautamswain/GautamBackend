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
import kotlinx.serialization.json.*
import net.sourceforge.tess4j.Tesseract
import org.apache.pdfbox.Loader
import org.apache.pdfbox.rendering.ImageType
import org.apache.pdfbox.rendering.PDFRenderer
import org.apache.pdfbox.text.PDFTextStripper
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.sql.Connection
import java.util.Base64
import java.util.zip.ZipInputStream
import javax.imageio.ImageIO
import org.apache.pdfbox.multipdf.Splitter

@Serializable
data class KycMasterRecord(
    val code: String,
    val name: String,
    val dob: String,
    val fathersName: String,
    val aadhaar: String,
    val pan: String,
    val drivingLicence: String,
    val accountNo: String,
    val ifsc: String
)

@Serializable
data class FileOcrDetail(
    val fileName: String,
    val ocrEngineUsed: String,
    val extractedCharCount: Int,
    val unreadableScan: Boolean,
    val matchedCategories: List<String>
)

@Serializable
data class KycVerificationResponse(
    val code: String,
    val employeeName: String,
    val statusMap: Map<String, String>,
    val verifiedSummary: String,
    val alerts: List<String>,
    val filesProcessed: List<FileOcrDetail>,
    val extractedData: Map<String, String> = emptyMap()
)

data class ExtractedDocPayload(
    val fileName: String,
    val mimeType: String,
    val rawBytes: ByteArray,
    var extractedText: String,
    var engineUsed: String
)

object KycDocumentVerifier {

    private val jsonParser = Json { ignoreUnknownKeys = true }
    private val supportedGeminiMimes = setOf(
        "application/pdf",
        "image/png",
        "image/jpeg",
        "image/webp"
    )

    private fun createOcrEngine(): Tesseract {
        return Tesseract().apply {
            val tessPath = listOfNotNull(
                System.getenv("TESSDATA_PREFIX"),
                "/usr/share/tesseract-ocr/5/tessdata",
                "/usr/share/tesseract-ocr/4.00/tessdata",
                "/usr/share/tessdata"
            ).firstOrNull { File(it).exists() } ?: "/usr/share/tesseract-ocr/5/tessdata"
            setDatapath(tessPath)
            setLanguage("eng")
            setOcrEngineMode(1)
            setPageSegMode(3)
        }
    }

    private fun guessMimeType(fileName: String): String {
        val lower = fileName.lowercase()
        return when {
            lower.endsWith(".pdf") -> "application/pdf"
            lower.endsWith(".png") -> "image/png"
            lower.endsWith(".jpg") || lower.endsWith(".jpeg") -> "image/jpeg"
            lower.endsWith(".webp") -> "image/webp"
            lower.endsWith(".docx") -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
            lower.endsWith(".doc") -> "application/msword"
            lower.endsWith(".txt") -> "text/plain"
            lower.endsWith(".csv") -> "text/csv"
            else -> "application/octet-stream"
        }
    }

    private fun resizeImageIfNeeded(img: BufferedImage, maxDim: Int = 1600): BufferedImage {
        val w = img.width
        val h = img.height
        if (w <= maxDim && h <= maxDim) return img

        val scale = if (w > h) maxDim.toDouble() / w else maxDim.toDouble() / h
        val newW = (w * scale).toInt()
        val newH = (h * scale).toInt()

        val resized = BufferedImage(newW, newH, BufferedImage.TYPE_INT_RGB)
        val g2d = resized.createGraphics()
        g2d.drawImage(img, 0, 0, newW, newH, null)
        g2d.dispose()
        return resized
    }

    private fun readZipEntryBounded(
        zis: ZipInputStream,
        maxBytesAllowed: Long,
        limitLabel: String
    ): ByteArray {
        val buffer = ByteArray(8192)
        val out = ByteArrayOutputStream()
        var readTotal = 0L
        while (true) {
            val n = zis.read(buffer)
            if (n == -1) break
            readTotal += n
            if (readTotal > maxBytesAllowed) {
                throw RuntimeException(limitLabel)
            }
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }

    private fun extractTextFromDocx(bytes: ByteArray): String {
        val maxXmlBytes = 10L * 1024 * 1024 // 10 MB per XML part
        val xmlParts = mutableListOf<Pair<String, String>>()

        ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                val entryName = entry.name.replace('\\', '/')
                val isTextPart = !entry.isDirectory && (
                    entryName.equals("word/document.xml", ignoreCase = true) ||
                        Regex("^word/(?:header|footer)\\d*\\.xml$", RegexOption.IGNORE_CASE).matches(entryName)
                    )
                if (isTextPart) {
                    val xmlBytes = readZipEntryBounded(
                        zis,
                        maxXmlBytes,
                        "DOCX XML exceeded maximum limit of 10 MB"
                    )
                    val plain = xmlBytes.toString(Charsets.UTF_8)
                        .replace(Regex("</w:p>|</w:tr>"), "\n")
                        .replace(Regex("<w:tab[^>]*/?>"), "\t")
                        .replace(Regex("<w:br[^>]*/?>"), "\n")
                        .replace(Regex("<[^>]+>"), " ")
                        .replace("&amp;", "&")
                        .replace("&lt;", "<")
                        .replace("&gt;", ">")
                        .replace("&quot;", "\"")
                        .replace("&apos;", "'")
                        .replace(Regex("[ \\t]+"), " ")
                        .trim()
                    if (plain.isNotBlank()) {
                        xmlParts.add(entryName.lowercase() to plain)
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }

        val ordered = xmlParts.sortedBy { (name, _) ->
            when {
                name.contains("header") -> 0
                name == "word/document.xml" -> 1
                else -> 2
            }
        }
        return ordered.joinToString("\n") { it.second }.trim()
    }

    /**
     * Unzips .zip archives recursively (max depth 2, max 25 MB uncompressed leaf bytes, max 100 files)
     * and runs Pass 1 extraction/OCR.
     */
    fun extractFilesAndTextPass1(rawFiles: List<Pair<String, ByteArray>>): List<ExtractedDocPayload> {
        val flattenedFiles = mutableListOf<Pair<String, ByteArray>>()
        var totalUncompressedBytes = 0L
        val maxBytes = 25L * 1024 * 1024 // 25 MB
        val maxFileCount = 100

        fun collect(fileName: String, bytes: ByteArray, depth: Int) {
            if (depth > 2) return
            val lower = fileName.lowercase().trim()
            if (lower.endsWith(".zip")) {
                ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        val normalizedEntry = entry.name.replace('\\', '/')
                        val entryName = normalizedEntry.substringAfterLast('/').trim()
                        if (!entry.isDirectory &&
                            entryName.isNotBlank() &&
                            !normalizedEntry.contains("__MACOSX/") &&
                            !entryName.startsWith("._")
                        ) {
                            val remaining = maxBytes - totalUncompressedBytes
                            if (remaining <= 0L) {
                                throw RuntimeException("ZIP extraction exceeded maximum uncompressed limit of 25 MB")
                            }
                            val entryBytes = readZipEntryBounded(
                                zis,
                                remaining,
                                "ZIP extraction exceeded maximum uncompressed limit of 25 MB"
                            )
                            collect(entryName, entryBytes, depth + 1)
                        }
                        zis.closeEntry()
                        entry = zis.nextEntry
                    }
                }
            } else {
                if (flattenedFiles.size >= maxFileCount) {
                    throw RuntimeException("Upload exceeded maximum limit of $maxFileCount files")
                }

                // 2 MB ରୁ ବଡ଼ PDF କୁ 2-2 ପେଜ୍‌ରେ ଭାଗ (split) କରିବ
                val pdfSplitThreshold = 2L * 1024 * 1024
                if (lower.endsWith(".pdf") && bytes.size > pdfSplitThreshold) {
                    val parts = splitPdfIntoChunks(fileName, bytes, pagesPerChunk = 2)
                    if (parts.size > 1) {
                        for ((partName, partBytes) in parts) {
                            flattenedFiles.add(partName to partBytes)
                        }
                        return
                    }
                }

                totalUncompressedBytes += bytes.size
                if (totalUncompressedBytes > maxBytes) {
                    throw RuntimeException("Upload exceeded maximum uncompressed limit of 25 MB")
                }
                flattenedFiles.add(fileName to bytes)
            }
        }

        for ((name, bytes) in rawFiles) {
            collect(name, bytes, 0)
        }

        val ocr = createOcrEngine()
        val results = mutableListOf<ExtractedDocPayload>()

        for ((fileName, bytes) in flattenedFiles) {
            val lower = fileName.lowercase()
            val mimeType = guessMimeType(fileName)
            var engine = "Tesseract"

            val text = try {
                when {
                    lower.endsWith(".pdf") -> {
                        val (pdfText, usedEngine) = extractTextFromPdf(bytes, ocr)
                        engine = usedEngine
                        pdfText
                    }
                    lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png") -> {
                        val img: BufferedImage? = ImageIO.read(ByteArrayInputStream(bytes))
                        if (img != null) {
                            val processedImg = resizeImageIfNeeded(img, 1600)
                            ocr.doOCR(processedImg)
                        } else ""
                    }
                    lower.endsWith(".webp") -> {
                        engine = "WebP"
                        "" // Pass 2 Gemini Flash OCR handles WebP reliably
                    }
                    lower.endsWith(".docx") -> {
                        engine = "DOCX-XML"
                        extractTextFromDocx(bytes)
                    }
                    lower.endsWith(".doc") -> {
                        engine = "Legacy-DOC"
                        ""
                    }
                    lower.endsWith(".txt") || lower.endsWith(".csv") -> {
                        engine = "PlainText"
                        bytes.toString(Charsets.UTF_8)
                    }
                    else -> ""
                }
            } catch (t: Throwable) {
                println("Pass 1 OCR warning for $fileName: ${t.message}")
                ""
            }

            results.add(
                ExtractedDocPayload(
                    fileName = fileName,
                    mimeType = mimeType,
                    rawBytes = bytes,
                    extractedText = text,
                    engineUsed = engine
                )
            )
        }

        return results
    }

    private fun extractTextFromPdf(pdfBytes: ByteArray, ocr: Tesseract): Pair<String, String> {
        Loader.loadPDF(pdfBytes).use { doc ->
            val stripper = PDFTextStripper()
            val embeddedText = stripper.getText(doc).orEmpty()
            if (embeddedText.replace(Regex("\\s+"), "").length >= 40) {
                return embeddedText to "PDFBox-Text"
            }

            val renderer = PDFRenderer(doc)
            val sb = StringBuilder()
            val maxPages = minOf(doc.numberOfPages, 8)
            for (pageIdx in 0 until maxPages) {
                var pageImage: java.awt.image.BufferedImage? = null
                try {
                    // 200f ବଦଳରେ 120f DPI -> RAM ପ୍ରାୟ 3 ଗୁଣ କମ୍ ଲାଗିବ
                    pageImage = renderer.renderImageWithDPI(pageIdx, 120f, ImageType.GRAY)
                    sb.append(ocr.doOCR(pageImage)).append("\n\u000C\n")
                } catch (t: Throwable) {
                    // କୌଣସି ପେଜ୍ ରେ OutOfMemoryError / ICC crash ହେଲେ 500 ନଦେଇ skip କରିବ (Gemini Flash ସମ୍ଭାଳି ନେବ)
                    System.err.println("PDFBox skipped page ${pageIdx + 1}: ${t::class.simpleName}")
                } finally {
                    pageImage?.flush()
                }
            }
            return sb.toString() to "Tesseract-PDF"
        }
    }


private fun splitPdfIntoChunks(
        originalName: String,
        pdfBytes: ByteArray,
        pagesPerChunk: Int = 2
    ): List<Pair<String, ByteArray>> {
        val baseName = originalName.removeSuffix(".pdf").removeSuffix(".PDF")
        val result = mutableListOf<Pair<String, ByteArray>>()
        try {
            Loader.loadPDF(pdfBytes).use { doc ->
                if (doc.numberOfPages <= pagesPerChunk) {
                    return listOf(originalName to pdfBytes)
                }
                val splitter = Splitter().apply { setSplitAtPage(pagesPerChunk) }
                val splitDocs = splitter.split(doc)
                try {
                    splitDocs.forEachIndexed { idx, partDoc ->
                        val startPage = idx * pagesPerChunk + 1
                        val endPage = minOf(startPage + partDoc.numberOfPages - 1, doc.numberOfPages)
                        ByteArrayOutputStream().use { out ->
                            partDoc.save(out)
                            result.add("${baseName}_p${startPage}-${endPage}.pdf" to out.toByteArray())
                        }
                    }
                } finally {
                    splitDocs.forEach { it.close() }
                }
            }
        } catch (t: Throwable) {
            println("PDF split skipped for $originalName: ${t::class.simpleName}")
            return listOf(originalName to pdfBytes)
        }
        return result
    }


    /**
     * Pass 2 Fallback: Calls Gemini Flash API on blurry/unreadable scans, WebP images, or unmatched KYC docs.
     */
    private fun extractWithGeminiFlashFallback(doc: ExtractedDocPayload): String {
        val apiKey = System.getenv("GEMINI_API_KEY")?.trim().orEmpty()
        if (apiKey.isBlank()) return ""
        if (doc.mimeType !in supportedGeminiMimes || doc.rawBytes.size > 15 * 1024 * 1024) return ""

        val modelId = System.getenv("GEMINI_OCR_MODEL")?.trim().takeIf { !it.isNullOrBlank() }
            ?: "gemini-3.5-flash-lite"
        val endpoint = "https://generativelanguage.googleapis.com/v1beta/models/$modelId:generateContent?key=$apiKey"

        val base64Data = Base64.getEncoder().encodeToString(doc.rawBytes)
        val prompt = """
            Extract all visible text and numbers accurately from this Indian KYC/employee document (even if tilted, stamped, or low resolution).
            Return a JSON object with:
            - "documentType": detected type (PAN Card, Aadhaar Card, Bank Passbook/Cheque, Driving Licence, Voter ID, Biodata, Matric Certificate, Intermediate Certificate, Police Verification, or Other)
            - "fullText": complete verbatim OCR text from all pages
            - "extractedNumbers": any PAN, Aadhaar, Bank Account Number, IFSC, DL number, or Voter EPIC number visible
        """.trimIndent()

        val requestJson = buildJsonObject {
            putJsonArray("contents") {
                addJsonObject {
                    putJsonArray("parts") {
                        addJsonObject { put("text", prompt) }
                        addJsonObject {
                            putJsonObject("inlineData") {
                                put("mimeType", doc.mimeType)
                                put("data", base64Data)
                            }
                        }
                    }
                }
            }
            putJsonObject("generationConfig") {
                put("temperature", 0.0)
                put("responseMimeType", "application/json")
            }
        }.toString()

        return try {
            val conn = (URI(endpoint).toURL().openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                connectTimeout = 15000
                readTimeout = 30000
                doOutput = true
            }

            conn.outputStream.use { it.write(requestJson.toByteArray(Charsets.UTF_8)) }

            if (conn.responseCode != 200) {
                val errorMsg = try {
                    conn.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
                } catch (_: Exception) { "" }
                println("Gemini OCR fallback HTTP ${conn.responseCode} for ${doc.fileName}: $errorMsg")
                return ""
            }

            val responseBody = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val root = jsonParser.parseToJsonElement(responseBody).jsonObject
            val candidateText = root["candidates"]?.jsonArray?.firstOrNull()
                ?.jsonObject?.get("content")?.jsonObject
                ?.get("parts")?.jsonArray?.firstOrNull()
                ?.jsonObject?.get("text")?.jsonPrimitive?.content.orEmpty()

            if (candidateText.isBlank()) return ""

            val structured = jsonParser.parseToJsonElement(candidateText).jsonObject
            val docType = structured["documentType"]?.jsonPrimitive?.content.orEmpty()
            val fullText = structured["fullText"]?.jsonPrimitive?.content.orEmpty()
            val nums = structured["extractedNumbers"]?.toString().orEmpty()

            "$docType\n$fullText\n$nums".trim()
        } catch (e: Exception) {
            println("Gemini OCR fallback exception for ${doc.fileName}: ${e.message}")
            ""
        }
    }

    private fun resolveCodeColumn(conn: Connection): String {
        val colMap = mutableMapOf<String, String>()
        conn.createStatement().use { stmt ->
            stmt.executeQuery("PRAGMA table_info(MasterData);").use { rs ->
                while (rs.next()) {
                    val colName = try {
                        rs.getString("name")
                    } catch (_: Exception) {
                        rs.getString(2)
                    }?.trim().orEmpty()
                    if (colName.isNotEmpty()) {
                        colMap[colName.lowercase()] = colName
                    }
                }
            }
        }
        return colMap["code_2"] ?: colMap["a3"] ?: "Code_2"
    }

    private fun cleanIfsc(raw: String): String {
        val upper = raw.uppercase()
        val ifscMatch = Regex("[A-Z]{4}0[A-Z0-9]{6}").find(upper)
        return ifscMatch?.value ?: upper.replace(Regex("[^A-Z0-9]"), "").take(11)
    }

    private fun cleanFormValue(raw: String?): String {
        val v = raw?.trim().orEmpty()
        return if (v.isBlank() || v == "-" || v.equals("null", true) || v.equals("n/a", true)) "" else v
    }

    fun fetchMasterRecord(conn: Connection, empCode: String): KycMasterRecord? {
        val codeCol = resolveCodeColumn(conn)
        val sql = """
            SELECT * FROM MasterData
            WHERE UPPER(TRIM("$codeCol")) = UPPER(TRIM(?))
            LIMIT 1
        """.trimIndent()

        conn.prepareStatement(sql).use { stmt ->
            stmt.setString(1, empCode)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) return null

                fun getCol(vararg names: String): String {
                    for (col in names) {
                        try {
                            val v = rs.getString(col)
                            if (!v.isNullOrBlank()) return v.trim()
                        } catch (_: Exception) {}
                    }
                    return ""
                }

                return KycMasterRecord(
                    code = getCol("Code_2", "a3").uppercase(),
                    name = getCol("employee_name_3", "a4"),
                    dob = getCol("dob_6", "a7"),
                    fathersName = getCol("fathers_name_4", "a5"),
                    aadhaar = getCol("aadhar_card_no_16", "a17").replace(Regex("\\D"), ""),
                    pan = getCol("pan_card_no_17", "a18").uppercase().replace(Regex("[^A-Z0-9]"), ""),
                    drivingLicence = getCol("driving_18", "a19").uppercase().replace(Regex("[^A-Z0-9]"), ""),
                    accountNo = getCol("bank_account_number_20", "a21").replace(Regex("\\D"), ""),
                    ifsc = cleanIfsc(getCol("ifsc_code_bank_branch_name_21", "a22"))
                )
            }
        }
    }

    fun mergeMasterWithFormFallback(
        dbMaster: KycMasterRecord?,
        empCode: String,
        formFields: Map<String, String>
    ): KycMasterRecord? {
        fun f(vararg keys: String): String {
            for (k in keys) {
                val v = cleanFormValue(formFields[k.lowercase()])
                if (v.isNotEmpty()) return v
            }
            return ""
        }

        val formName = f("empName", "employeeName", "name")
        val formDob = f("dob", "dateOfBirth")
        val formFathers = f("fathersName", "fatherName")
        val formAadhaar = f("aadhaar", "aadhar", "uid").replace(Regex("\\D"), "")
        val formPan = f("pan", "panNo").uppercase().replace(Regex("[^A-Z0-9]"), "")
        val formDl = f("drivingLicence", "dl", "driving").uppercase().replace(Regex("[^A-Z0-9]"), "")
        val formAccount = f("accountNo", "accountNumber").replace(Regex("\\D"), "")
        val formIfsc = cleanIfsc(f("ifsc", "ifscCode"))

        if (dbMaster != null) {
            return dbMaster.copy(
                code = dbMaster.code.ifBlank { empCode.uppercase() },
                name = dbMaster.name.ifBlank { formName },
                dob = dbMaster.dob.ifBlank { formDob },
                fathersName = dbMaster.fathersName.ifBlank { formFathers },
                aadhaar = dbMaster.aadhaar.ifBlank { formAadhaar },
                pan = dbMaster.pan.ifBlank { formPan },
                drivingLicence = dbMaster.drivingLicence.ifBlank { formDl },
                accountNo = dbMaster.accountNo.ifBlank { formAccount },
                ifsc = dbMaster.ifsc.ifBlank { formIfsc }
            )
        }

        val hasFallbackData = formName.isNotBlank() ||
            formPan.isNotBlank() ||
            formAadhaar.isNotBlank() ||
            formAccount.isNotBlank() ||
            formIfsc.isNotBlank() ||
            formDl.isNotBlank()

        if (!hasFallbackData) return null

        return KycMasterRecord(
            code = empCode.uppercase(),
            name = formName,
            dob = formDob,
            fathersName = formFathers,
            aadhaar = formAadhaar,
            pan = formPan,
            drivingLicence = formDl,
            accountNo = formAccount,
            ifsc = formIfsc
        )
    }

    /**
     * Runs verification on Pass 1 OCR; automatically invokes Gemini Flash fallback on weak/unmatched supported files.
     */
    fun verifyDocumentsWithFallback(
        master: KycMasterRecord,
        docs: List<ExtractedDocPayload>,
        extraAlerts: List<String> = emptyList()
    ): KycVerificationResponse {
        val initialResult = evaluateVerification(master, docs, extraAlerts)

        val coreMissing = initialResult.statusMap["pan"]?.contains("missing") == true ||
            initialResult.statusMap["aadhaar"]?.contains("missing") == true ||
            initialResult.statusMap["accountNumber"]?.contains("missing") == true ||
            initialResult.statusMap["ifscCode"]?.contains("missing") == true

        var anyFallbackTriggered = false

        docs.forEachIndexed { idx, doc ->
            if (doc.mimeType !in supportedGeminiMimes) return@forEachIndexed
            val detail = initialResult.filesProcessed.getOrNull(idx)
            val needsFallback = (detail?.unreadableScan == true) ||
                (coreMissing && detail?.matchedCategories?.isEmpty() == true)

            if (needsFallback) {
                val geminiText = extractWithGeminiFlashFallback(doc)
                if (geminiText.replace(Regex("\\s+"), "").length >= 25) {
                    doc.extractedText = "${doc.extractedText}\n\u000C\n$geminiText".trim()
                    doc.engineUsed = "${doc.engineUsed}+GeminiFlash"
                    anyFallbackTriggered = true
                }
            }
        }

        return if (anyFallbackTriggered) {
            evaluateVerification(master, docs, extraAlerts)
        } else {
            initialResult
        }
    }

    private fun evaluateVerification(
        master: KycMasterRecord,
        extractedDocs: List<ExtractedDocPayload>,
        extraAlerts: List<String> = emptyList()
    ): KycVerificationResponse {
        var panOk = false
        var aadhaarOk = false
        var accountOk = false
        var ifscOk = false
        var dlOk = false
        var voterOk = false
        var biodataOk = false
        var matricOk = false
        var interOk = false
        var policeOk = false

        var extractedPan = ""
        var extractedAadhaar = ""
        var extractedIfsc = ""
        var extractedAccount = ""

        val alerts = extraAlerts.toMutableList()
        val fileDetails = mutableListOf<FileOcrDetail>()

        val ignoreTitles = setOf("mr", "mrs", "ms", "miss", "shri", "smt", "kumari", "late", "dr")
        val nameTokens = master.name.lowercase()
            .replace(Regex("[^a-z\\s]"), " ")
            .split(Regex("\\s+"))
            .filter { it.length >= 3 && it !in ignoreTitles }

        val excludeAccPrefix = Regex(
            "(?:mobile|phone|contact|tel|fax|micr|cif|customer\\s*id|aadhaa?r|uid|enrol+ment|vid|pin)[\\s:\\.\\-]*$",
            RegexOption.IGNORE_CASE
        )

        for (doc in extractedDocs) {
            val fileName = doc.fileName
            val rawText = doc.extractedText
            val cleanFile = fileName.lowercase()
            val isLegacyDoc = cleanFile.endsWith(".doc")
            val strippedLen = rawText.replace(Regex("\\s+"), "").length
            val unreadable = !isLegacyDoc && strippedLen < 25
            val matchedInThisFile = mutableListOf<String>()

            if (isLegacyDoc) {
                alerts.add("\"$fileName\": Legacy .doc format unsupported — please upload PDF or DOCX")
            } else if (unreadable) {
                alerts.add("\"$fileName\": Blurry or unreadable scan (low OCR text)")
            }

            val nonBlankPages = rawText.split('\u000C').filter { it.isNotBlank() }
            val isSinglePageDoc = nonBlankPages.size <= 1
            val isBiodataByFile = Regex("\\b(?:bio[\\s\\-]?data|resume|cv)\\b", RegexOption.IGNORE_CASE)
                .containsMatchIn(cleanFile)

            for (pageText in nonBlankPages) {
                val combined = "$cleanFile\n$pageText"
                val upperNorm = combined.uppercase().replace(Regex("[^A-Z0-9]"), "")
                val lowerPage = pageText.lowercase()

                val biodataHits = Regex(
                    "\\b(?:bio[\\s\\-]?data|curriculum\\s+vitae|resume|career\\s+objective|educational\\s+qualification|academic\\s+qualification|work\\s+experience|hobbies|languages\\s+known|marital\\s+status|declaration)\\b",
                    RegexOption.IGNORE_CASE
                ).findAll(pageText).count()

                val hasStrongKycHeader = Regex(
                    "\\b(?:income\\s+tax\\s+department|permanent\\s+account\\s+number|uidai|unique\\s+identification|mera\\s+aadhaar|passbook|cancelled\\s+cheque|driving\\s+licen[cs]e|election\\s+commission\\s+of\\s+india)\\b",
                    RegexOption.IGNORE_CASE
                ).containsMatchIn(pageText)

                val isBiodataPage = (biodataHits >= 2 && !hasStrongKycHeader) ||
                    (isBiodataByFile && isSinglePageDoc && !hasStrongKycHeader)

                val matchedNameCount = nameTokens.count { token ->
                    Regex("\\b${Regex.escape(token)}\\b", RegexOption.IGNORE_CASE).containsMatchIn(lowerPage)
                }
                val nameMatches = nameTokens.isEmpty() ||
                    (nameTokens.size == 1 && matchedNameCount == 1) ||
                    matchedNameCount >= 2

                if (isBiodataPage) {
                    biodataOk = true
                    matchedInThisFile.add("Biodata")
                }

                if (!isBiodataPage) {
                    if (extractedPan.isBlank()) {
                        val panMatcher = Regex(
                            "\\b([A-Z]{3}[PCHFATBLJG][A-Z](?!0000)[0-9]{4}[A-Z])\\b",
                            RegexOption.IGNORE_CASE
                        ).find(pageText)
                        if (panMatcher != null) {
                            extractedPan = panMatcher.groupValues[1].uppercase()
                        }
                    }

                    if (extractedAadhaar.isBlank()) {
                        val aadhaarMatcher = Regex("\\b([2-9][0-9]{3}[\\s\\-]?[0-9]{4}[\\s\\-]?[0-9]{4})\\b").find(pageText)
                        if (aadhaarMatcher != null) {
                            val digits = aadhaarMatcher.groupValues[1].replace(Regex("\\D"), "")
                            if (digits.length == 12) {
                                val last4 = digits.takeLast(4)
                                extractedAadhaar = "XXXX-XXXX-$last4"
                            }
                        }
                    }

                    if (extractedIfsc.isBlank()) {
                        val ifscMatcher = Regex("\\b([A-Z]{4}0[A-Z0-9]{6})\\b", RegexOption.IGNORE_CASE).find(pageText)
                        if (ifscMatcher != null) {
                            extractedIfsc = ifscMatcher.groupValues[1].uppercase()
                        }
                    }

                    if (extractedAccount.isBlank()) {
                        val labeledAcc = Regex(
                            "(?:account\\s*(?:no\\.?|number|#)?|a\\s*/\\s*c\\s*(?:no\\.?|number)?|acct\\s*(?:no\\.?)?)[\\s:\\.\\-]*([0-9]{9,18})\\b",
                            RegexOption.IGNORE_CASE
                        ).find(pageText)
                        if (labeledAcc != null) {
                            val cand = labeledAcc.groupValues[1]
                            if (cand != master.aadhaar) {
                                extractedAccount = cand
                            }
                        } else {
                            val hasBankMarker = Regex(
                                "\\b(?:passbook|cancelled\\s+cheque|cheque|account\\s+statement|cif|micr|ifsc|savings|current\\s+account|branch\\s+code|customer\\s+id|bank|a/c|account\\s+no)\\b",
                                RegexOption.IGNORE_CASE
                            ).containsMatchIn(pageText)
                            if (hasBankMarker) {
                                for (m in Regex("\\b([0-9]{9,18})\\b").findAll(pageText)) {
                                    val cand = m.groupValues[1]
                                    if (cand == master.aadhaar) continue
                                    val startCtx = maxOf(0, m.range.first - 25)
                                    val before = pageText.substring(startCtx, m.range.first)
                                    if (excludeAccPrefix.containsMatchIn(before)) continue
                                    extractedAccount = cand
                                    break
                                }
                            }
                        }
                    }
                }

                if (!panOk && !isBiodataPage && master.pan.length == 10 && upperNorm.contains(master.pan)) {
                    val hasPanMarker = Regex("\\b(?:income\\s+tax\\s+department|permanent\\s+account\\s+number|govt\\.?\\s+of\\s+india|pan\\s+card)\\b", RegexOption.IGNORE_CASE).containsMatchIn(pageText) ||
                        Regex("\\bpan\\b", RegexOption.IGNORE_CASE).containsMatchIn(cleanFile)
                    if (hasPanMarker) {
                        panOk = true
                        matchedInThisFile.add("PAN")
                    }
                }

                if (!aadhaarOk && !isBiodataPage && master.aadhaar.length == 12 && upperNorm.contains(master.aadhaar)) {
                    val hasAadhaarMarker = Regex("\\b(?:unique\\s+identification|uidai|government\\s+of\\s+india|mera\\s+aadhaar|enrolment|enrollment|vid\\s*:|aadhaar|aadhar)\\b", RegexOption.IGNORE_CASE).containsMatchIn(pageText) ||
                        Regex("\\b(?:aadhaar|aadhar|uid)\\b", RegexOption.IGNORE_CASE).containsMatchIn(cleanFile)
                    if (hasAadhaarMarker) {
                        aadhaarOk = true
                        matchedInThisFile.add("Aadhaar")
                    }
                }

                if (!accountOk && !isBiodataPage && master.accountNo.length >= 6 && upperNorm.contains(master.accountNo)) {
                    val hasBankMarker = Regex("\\b(?:passbook|cancelled\\s+cheque|cheque|account\\s+statement|cif|micr|ifsc|savings|current\\s+account|branch\\s+code|customer\\s+id|bank)\\b", RegexOption.IGNORE_CASE).containsMatchIn(pageText) ||
                        Regex("\\b(?:bank|passbook|cheque|statement)\\b", RegexOption.IGNORE_CASE).containsMatchIn(cleanFile)
                    if (hasBankMarker) {
                        accountOk = true
                        matchedInThisFile.add("Bank Account")
                    }
                }

                if (!ifscOk && !isBiodataPage && master.ifsc.length == 11 && upperNorm.contains(master.ifsc)) {
                    ifscOk = true
                    matchedInThisFile.add("IFSC")
                }

                if (!dlOk && !isBiodataPage) {
                    val hasDlMarker = Regex("\\b(?:driving\\s+licen[cs]e|indian\\s+union\\s+driving|transport\\s+department|motor\\s+vehicles|lmv|mcwg|cov|valid\\s+till|dl\\s*no)\\b", RegexOption.IGNORE_CASE).containsMatchIn(pageText) ||
                        Regex("\\b(?:od|or)[0-9]{2}[\\s\\-]?[0-9]{11}\\b", RegexOption.IGNORE_CASE).containsMatchIn(pageText) ||
                        (master.drivingLicence.length >= 8 && upperNorm.contains(master.drivingLicence)) ||
                        Regex("\\b(?:dl|driving|licen[cs]e)\\b", RegexOption.IGNORE_CASE).containsMatchIn(cleanFile)
                    if (hasDlMarker && (nameMatches || Regex("\\b(?:dl|driving|licen[cs]e)\\b", RegexOption.IGNORE_CASE).containsMatchIn(cleanFile))) {
                        dlOk = true
                        matchedInThisFile.add("Driving Licence")
                    }
                }

                if (!voterOk && !isBiodataPage) {
                    val hasVoterMarker = Regex("\\b(?:election\\s+commission\\s+of\\s+india|elector'?s?\\s+photo\\s+identity|epic\\s*no|voter\\s+id|electoral\\s+registration\\s+officer|assembly\\s+constituency)\\b", RegexOption.IGNORE_CASE).containsMatchIn(pageText) ||
                        Regex("\\b[A-Z]{3}[0-9]{7}\\b").containsMatchIn(pageText) ||
                        Regex("\\b(?:voter|epic|election)\\b", RegexOption.IGNORE_CASE).containsMatchIn(cleanFile)
                    if (hasVoterMarker && (nameMatches || Regex("\\b(?:voter|epic)\\b", RegexOption.IGNORE_CASE).containsMatchIn(cleanFile))) {
                        voterOk = true
                        matchedInThisFile.add("Voter Card")
                    }
                }

                if (!matricOk && !isBiodataPage) {
                    val hasMatricHeader = Regex("\\b(?:board\\s+of\\s+secondary\\s+education|high\\s+school\\s+certificate|annual\\s+high\\s+school|supplementary\\s+high\\s+school|secondary\\s+school\\s+examination|central\\s+board\\s+of\\s+secondary|all\\s+india\\s+secondary|indian\\s+certificate\\s+of\\s+secondary|matriculation|bse[\\s,]+odisha)\\b", RegexOption.IGNORE_CASE).containsMatchIn(pageText)
                    val hasCertFields = Regex("\\b(?:roll\\s*(?:no|code|number)|regd\\.?\\s*no|registration\\s*no|total\\s+marks|marks\\s+secured|first\\s+division|second\\s+division|third\\s+division|passed\\s+the|date\\s+of\\s+birth|father'?s\\s+name|certified\\s+that)\\b", RegexOption.IGNORE_CASE).containsMatchIn(pageText)
                    val hasMatricFile = Regex("\\b(?:matric|10th|tenth|hsc|bse|high[\\s_\\-]?school)\\b", RegexOption.IGNORE_CASE).containsMatchIn(cleanFile)
                    if ((hasMatricHeader && hasCertFields && nameMatches) || (hasMatricFile && hasCertFields)) {
                        matricOk = true
                        matchedInThisFile.add("Matric Certificate")
                    }
                }

                if (!interOk && !isBiodataPage) {
                    val hasInterHeader = Regex("\\b(?:council\\s+of\\s+higher\\s+secondary|higher\\s+secondary|intermediate|senior\\s+secondary|chse|\\+2\\s+examination|class\\s+xii)\\b", RegexOption.IGNORE_CASE).containsMatchIn(pageText)
                    val hasMarksFields = Regex("\\b(?:roll\\s*(?:no|number)|regd\\.?\\s*no|registration\\s*no|total\\s+marks|marks\\s+secured|division|stream|science|commerce|arts|passed)\\b", RegexOption.IGNORE_CASE).containsMatchIn(pageText)
                    val hasInterFile = Regex("\\b(?:plus2|\\+2|12th|twelfth|chse|inter|intermediate)\\b", RegexOption.IGNORE_CASE).containsMatchIn(cleanFile)
                    if ((hasInterHeader && hasMarksFields && nameMatches) || (hasInterFile && hasMarksFields)) {
                        interOk = true
                        matchedInThisFile.add("Intermediate Certificate")
                    }
                }

                if (!policeOk && !isBiodataPage) {
                    val hasPoliceMarker = Regex("\\b(?:police\\s+verification|character\\s+certificate|antecedent|criminal\\s+record|no\\s+adverse\\s+report|superintendent\\s+of\\s+police|commissionerate\\s+police|odisha\\s+police|police\\s+station|s\\.?p\\.?\\s+office|pcc)\\b", RegexOption.IGNORE_CASE).containsMatchIn(pageText)
                    val hasPoliceFile = Regex("\\b(?:police|pcc|verification|character[\\s_\\-]?cert)\\b", RegexOption.IGNORE_CASE).containsMatchIn(cleanFile)
                    if ((hasPoliceMarker && nameMatches) || (hasPoliceFile && hasPoliceMarker)) {
                        policeOk = true
                        matchedInThisFile.add("Police Verification")
                    }
                }
            }

            fileDetails.add(
                FileOcrDetail(
                    fileName = fileName,
                    ocrEngineUsed = doc.engineUsed,
                    extractedCharCount = strippedLen,
                    unreadableScan = unreadable,
                    matchedCategories = matchedInThisFile.distinct()
                )
            )
        }

        val statusMap = linkedMapOf(
            "pan" to if (panOk) "PAN verified OK" else "PAN missing / not matched",
            "aadhaar" to if (aadhaarOk) "Aadhaar verified OK" else "Aadhaar missing / not matched",
            "accountNumber" to if (accountOk) "Account number verified OK" else "Account number missing / not matched",
            "ifscCode" to if (ifscOk) "IFSC code verified OK" else "IFSC code missing / not matched",
            "drivingLicence" to if (dlOk) "Driving licence verified OK" else "Driving licence missing",
            "voterCard" to if (voterOk) "Voter card verified OK" else "Voter card missing",
            "biodata" to if (biodataOk) "Biodata verified OK" else "Biodata missing",
            "matricCertificate" to if (matricOk) "Matric certificate verified OK" else "Matric certificate missing",
            "intermediateCertificate" to if (interOk) "Intermediate certificate verified OK" else "Intermediate certificate missing",
            "policeVerification" to if (policeOk) "Police verification verified OK" else "Police verification missing"
        )

        val extractedData = mutableMapOf<String, String>()
        if (extractedPan.isNotBlank()) extractedData["pan"] = extractedPan
        if (extractedAadhaar.isNotBlank()) extractedData["aadhaar"] = extractedAadhaar
        if (extractedIfsc.isNotBlank()) extractedData["ifscCode"] = extractedIfsc
        if (extractedAccount.isNotBlank()) extractedData["accountNumber"] = extractedAccount

        return KycVerificationResponse(
            code = master.code,
            employeeName = master.name,
            statusMap = statusMap,
            verifiedSummary = statusMap.values.joinToString(", "),
            alerts = alerts,
            filesProcessed = fileDetails,
            extractedData = extractedData
        )
    }
}

fun Route.kycVerificationRoutes(dbConnectionProvider: () -> Connection) {
    post("/api/turso/verify-kyc") {
        var empCode = call.request.queryParameters["code"].orEmpty().trim().uppercase()
        val formFields = mutableMapOf<String, String>()
        val uploadedFiles = mutableListOf<Pair<String, ByteArray>>()

        try {
            val multipart = call.receiveMultipart()
            multipart.forEachPart { part ->
                try {
                    when (part) {
                        is PartData.FormItem -> {
                            val key = part.name?.trim()?.lowercase().orEmpty()
                            val value = part.value.trim()
                            if (key.isNotEmpty() && value.isNotEmpty()) {
                                formFields[key] = value
                                if (key == "code" || key == "empcode") {
                                    empCode = value.uppercase()
                                }
                            }
                        }
                        is PartData.FileItem -> {
                            val fileName = part.originalFileName ?: "upload.bin"
                            val bytes = part.streamProvider().readBytes()
                            if (bytes.isNotEmpty()) {
                                uploadedFiles.add(fileName to bytes)
                            }
                        }
                        else -> {}
                    }
                } finally {
                    part.dispose()
                }
            }

            if (empCode.isBlank()) {
                return@post call.respond(HttpStatusCode.BadRequest, mapOf("error" to "Missing employee code (e.g., ADKR2092)"))
            }
            if (uploadedFiles.isEmpty()) {
                return@post call.respond(HttpStatusCode.BadRequest, mapOf("error" to "No files uploaded (attach image, PDF, DOCX, or ZIP)"))
            }

            val verificationResult = withContext(Dispatchers.IO) {
                val extraAlerts = mutableListOf<String>()
                val dbMaster = try {
                    dbConnectionProvider().use { conn ->
                        KycDocumentVerifier.fetchMasterRecord(conn, empCode)
                    }
                } catch (dbErr: Exception) {
                    val fallbackCheck = KycDocumentVerifier.mergeMasterWithFormFallback(null, empCode, formFields)
                    if (fallbackCheck != null) {
                        extraAlerts.add("MasterData lookup warning (verified using submitted form data): ${dbErr.message}")
                        null
                    } else {
                        throw dbErr
                    }
                }

                val master = KycDocumentVerifier.mergeMasterWithFormFallback(dbMaster, empCode, formFields)
                    ?: throw IllegalArgumentException("Employee $empCode not found in MasterData and no fallback KYC form data supplied")

                val pass1Docs = KycDocumentVerifier.extractFilesAndTextPass1(uploadedFiles)
                KycDocumentVerifier.verifyDocumentsWithFallback(master, pass1Docs, extraAlerts)
            }

            call.respond(HttpStatusCode.OK, verificationResult)
        } catch (e: IllegalArgumentException) {
            call.respond(HttpStatusCode.NotFound, mapOf("error" to (e.message ?: "Employee not found")))
        } catch (e: Exception) {
            e.printStackTrace()
            call.respond(
                HttpStatusCode.InternalServerError,
                mapOf("error" to (e.localizedMessage ?: "KYC verification failed"))
            )
        }
    }
}