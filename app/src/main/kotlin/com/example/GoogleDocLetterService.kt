package com.example

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import javax.imageio.ImageIO

object GoogleDocLetterService {

    private val httpClient: HttpClient = HttpClient.newBuilder().build()
    private val json = Json { ignoreUnknownKeys = true }

    fun extractDocId(rawLink: String): String {
        val trimmed = rawLink.trim()
        if (trimmed.contains("/d/")) {
            return trimmed.substringAfter("/d/").substringBefore("/").substringBefore("?").trim()
        }
        return trimmed
    }

    fun parseTemplateDocIds(templeteField: String): List<String> {
        return templeteField.split("~")
            .map { extractDocId(it) }
            .filter { it.isNotBlank() }
    }

    suspend fun generatePdfFromGoogleDocTemplate(
        templateDocId: String,
        tempTitle: String,
        emp: MasterEmployeeData,
        row: BulkLetterRow,
        responsibleBranches: String,
        probationPeriod: String,
        resolvedWef: String,
        effectiveLetterDate: String,
        passcode: String,
        accessToken: String
    ): ByteArray = withContext(Dispatchers.IO) {
        val copyBody = buildJsonObject {
            put("name", tempTitle)
            put("mimeType", "application/vnd.google-apps.document")
        }.toString()
        val copyReq = HttpRequest.newBuilder()
            .uri(URI.create("https://www.googleapis.com/drive/v3/files/$templateDocId/copy"))
            .header("Authorization", "Bearer $accessToken")
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(copyBody, StandardCharsets.UTF_8))
            .build()

        val copyResp = httpClient.send(copyReq, HttpResponse.BodyHandlers.ofString())
        if (copyResp.statusCode() !in 200..299) {
            throw RuntimeException("Drive copy failed (${copyResp.statusCode()}): ${copyResp.body()}")
        }
        val copiedDocId = json.parseToJsonElement(copyResp.body())
            .jsonObject["id"]?.jsonPrimitive?.content
            ?: throw RuntimeException("Missing copied Google Doc ID")

        var tempQrFileId: String? = null

        try {
            val replacements = buildPlaceholderMap(
                emp = emp,
                row = row,
                responsibleBranches = responsibleBranches,
                probationPeriod = probationPeriod,
                resolvedWef = resolvedWef,
                effectiveLetterDate = effectiveLetterDate,
                passcode = passcode
            )

            // 1. Replace all standard placeholders (excluding {x} and {x1} so indices stay accurate)
            val textRequests = buildJsonArray {
                for ((placeholder, value) in replacements) {
                    if (placeholder.equals("{x}", ignoreCase = true) || placeholder.equals("{x1}", ignoreCase = true)) continue
                    addJsonObject {
                        putJsonObject("replaceAllText") {
                            putJsonObject("containsText") {
                                put("text", placeholder)
                                put("matchCase", false)
                            }
                            put("replaceText", value)
                        }
                    }
                }
            }

            if (textRequests.isNotEmpty()) {
                val batchBody = buildJsonObject { put("requests", textRequests) }.toString()
                val batchReq = HttpRequest.newBuilder()
                    .uri(URI.create("https://docs.googleapis.com/v1/documents/$copiedDocId:batchUpdate"))
                    .header("Authorization", "Bearer $accessToken")
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(batchBody, StandardCharsets.UTF_8))
                    .build()

                val batchResp = httpClient.send(batchReq, HttpResponse.BodyHandlers.ofString())
                if (batchResp.statusCode() !in 200..299) {
                    throw RuntimeException("Docs text replace failed (${batchResp.statusCode()}): ${batchResp.body()}")
                }
            }

            // 2. Replace {X1} / {x1} placeholder directly with the QR code image
            if (passcode.isNotBlank()) {
                val qrBytes = generateQrCodePngBytes(passcode)
                val uploaded = uploadPublicTempImage(qrBytes, accessToken)
                if (uploaded != null) {
                    tempQrFileId = uploaded.first
                    val publicImageUrl = uploaded.second
                    replacePlaceholderWithQrImage(copiedDocId, "{x1}", publicImageUrl, accessToken)
                }
            }

            // 3. Replace {X} / {x} with passcode text, and remove any leftover {x1} if passcode was blank
            val passcodeRequest = buildJsonObject {
                putJsonArray("requests") {
                    addJsonObject {
                        putJsonObject("replaceAllText") {
                            putJsonObject("containsText") {
                                put("text", "{x}")
                                put("matchCase", false)
                            }
                            put("replaceText", passcode)
                        }
                    }
                    addJsonObject {
                        putJsonObject("replaceAllText") {
                            putJsonObject("containsText") {
                                put("text", "{x1}")
                                put("matchCase", false)
                            }
                            put("replaceText", "")
                        }
                    }
                }
            }.toString()
            val passcodeReq = HttpRequest.newBuilder()
                .uri(URI.create("https://docs.googleapis.com/v1/documents/$copiedDocId:batchUpdate"))
                .header("Authorization", "Bearer $accessToken")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(passcodeRequest, StandardCharsets.UTF_8))
                .build()
            httpClient.send(passcodeReq, HttpResponse.BodyHandlers.ofString())

            // 4. Export as PDF
            val exportReq = HttpRequest.newBuilder()
                .uri(URI.create("https://www.googleapis.com/drive/v3/files/$copiedDocId/export?mimeType=application/pdf"))
                .header("Authorization", "Bearer $accessToken")
                .GET()
                .build()

            val exportResp = httpClient.send(exportReq, HttpResponse.BodyHandlers.ofByteArray())
            if (exportResp.statusCode() !in 200..299) {
                throw RuntimeException("PDF export failed (${exportResp.statusCode()})")
            }
            exportResp.body()
        } finally {
            if (tempQrFileId != null) {
                try {
                    val delImgReq = HttpRequest.newBuilder()
                        .uri(URI.create("https://www.googleapis.com/drive/v3/files/$tempQrFileId"))
                        .header("Authorization", "Bearer $accessToken")
                        .DELETE()
                        .build()
                    httpClient.send(delImgReq, HttpResponse.BodyHandlers.ofString())
                } catch (_: Exception) {}
            }

            val delReq = HttpRequest.newBuilder()
                .uri(URI.create("https://www.googleapis.com/drive/v3/files/$copiedDocId"))
                .header("Authorization", "Bearer $accessToken")
                .DELETE()
                .build()
            httpClient.send(delReq, HttpResponse.BodyHandlers.ofString())
        }
    }

    private fun generateQrCodePngBytes(text: String): ByteArray {
        val hints = hashMapOf<EncodeHintType, Any>()
        hints[EncodeHintType.MARGIN] = 1
        hints[EncodeHintType.ERROR_CORRECTION] = ErrorCorrectionLevel.L

        val bitMatrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 200, 200, hints)
        val width = bitMatrix.width
        val height = bitMatrix.height
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        for (x in 0 until width) {
            for (y in 0 until height) {
                image.setRGB(x, y, if (bitMatrix[x, y]) 0xFF000000.toInt() else 0xFFFFFFFF.toInt())
            }
        }
        val baos = ByteArrayOutputStream()
        ImageIO.write(image, "png", baos)
        return baos.toByteArray()
    }

    /**
     * Uploads QR PNG to Drive, makes it publicly readable, and returns Pair(fileId, directPublicImageUrl)
     * using lh3.googleusercontent.com so Google Docs API insertInlineImage fetches it without auth redirect failures.
     */
    private fun uploadPublicTempImage(pngBytes: ByteArray, accessToken: String): Pair<String, String>? {
        val metadata = buildJsonObject {
            put("name", "temp_qr_${System.currentTimeMillis()}.png")
            put("mimeType", "image/png")
        }.toString()

        val boundary = "foo_bar_baz_qr"
        val bodyBytes = ByteArrayOutputStream().apply {
            write("--$boundary\r\n".toByteArray())
            write("Content-Type: application/json; charset=UTF-8\r\n\r\n".toByteArray())
            write(metadata.toByteArray())
            write("\r\n--$boundary\r\n".toByteArray())
            write("Content-Type: image/png\r\n\r\n".toByteArray())
            write(pngBytes)
            write("\r\n--$boundary--\r\n".toByteArray())
        }.toByteArray()

        val uploadReq = HttpRequest.newBuilder()
            .uri(URI.create("https://www.googleapis.com/upload/drive/v3/files?uploadType=multipart"))
            .header("Authorization", "Bearer $accessToken")
            .header("Content-Type", "multipart/related; boundary=$boundary")
            .POST(HttpRequest.BodyPublishers.ofByteArray(bodyBytes))
            .build()

        val uploadResp = httpClient.send(uploadReq, HttpResponse.BodyHandlers.ofString())
        if (uploadResp.statusCode() !in 200..299) {
            println("QR TEMP UPLOAD FAILED (${uploadResp.statusCode()}): ${uploadResp.body()}")
            return null
        }

        val fileId = json.parseToJsonElement(uploadResp.body()).jsonObject["id"]?.jsonPrimitive?.content ?: return null

        val permBody = buildJsonObject {
            put("role", "reader")
            put("type", "anyone")
        }.toString()
        val permReq = HttpRequest.newBuilder()
            .uri(URI.create("https://www.googleapis.com/drive/v3/files/$fileId/permissions"))
            .header("Authorization", "Bearer $accessToken")
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(permBody, StandardCharsets.UTF_8))
            .build()
        val permResp = httpClient.send(permReq, HttpResponse.BodyHandlers.ofString())
        if (permResp.statusCode() !in 200..299) {
            println("QR PERMISSION FAILED (${permResp.statusCode()}): ${permResp.body()}")
        }

        // Direct Google CDN URL that Google Docs API insertInlineImage accepts reliably
        val directPublicUrl = "https://lh3.googleusercontent.com/d/$fileId=s220"
        return fileId to directPublicUrl
    }

    private data class PlaceholderOccurrence(
        val segmentId: String?,
        val startIndex: Int,
        val endIndex: Int
    )

    private fun replacePlaceholderWithQrImage(
        docId: String,
        placeholder: String,
        imageUrl: String,
        accessToken: String
    ) {
        val getReq = HttpRequest.newBuilder()
            .uri(URI.create("https://docs.googleapis.com/v1/documents/$docId"))
            .header("Authorization", "Bearer $accessToken")
            .GET()
            .build()

        val getResp = httpClient.send(getReq, HttpResponse.BodyHandlers.ofString())
        if (getResp.statusCode() !in 200..299) return

        val docJson = json.parseToJsonElement(getResp.body()).jsonObject
        val occurrences = mutableListOf<PlaceholderOccurrence>()

        fun scanStructuralElements(elements: JsonArray?, segmentId: String?) {
            if (elements == null) return
            for (el in elements) {
                val obj = el.jsonObject
                val pElements = obj["paragraph"]?.jsonObject?.get("elements")?.jsonArray
                if (pElements != null) {
                    // Concatenate runs within the paragraph so split formatting like "{" + "X1}" is still matched
                    val fullText = StringBuilder()
                    val indexMap = mutableListOf<Int>()
                    for (pEl in pElements) {
                        val pObj = pEl.jsonObject
                        val content = pObj["textRun"]?.jsonObject?.get("content")?.jsonPrimitive?.contentOrNull
                        val baseStart = pObj["startIndex"]?.jsonPrimitive?.intOrNull
                        if (content != null && baseStart != null) {
                            for (i in content.indices) {
                                fullText.append(content[i])
                                indexMap.add(baseStart + i)
                            }
                        }
                    }

                    val paraStr = fullText.toString()
                    var searchFrom = 0
                    while (true) {
                        val idx = paraStr.indexOf(placeholder, searchFrom, ignoreCase = true)
                        if (idx < 0) break
                        val startDocIdx = indexMap[idx]
                        val endDocIdx = indexMap[idx + placeholder.length - 1] + 1
                        occurrences.add(
                            PlaceholderOccurrence(
                                segmentId = segmentId,
                                startIndex = startDocIdx,
                                endIndex = endDocIdx
                            )
                        )
                        searchFrom = idx + placeholder.length
                    }
                }

                obj["table"]?.jsonObject?.get("tableRows")?.jsonArray?.forEach { rowEl ->
                    rowEl.jsonObject["tableCells"]?.jsonArray?.forEach { cellEl ->
                        scanStructuralElements(cellEl.jsonObject["content"]?.jsonArray, segmentId)
                    }
                }
            }
        }

        // Scan body, headers, and footers
        scanStructuralElements(docJson["body"]?.jsonObject?.get("content")?.jsonArray, null)
        docJson["headers"]?.jsonObject?.forEach { (hId, hVal) ->
            scanStructuralElements(hVal.jsonObject["content"]?.jsonArray, hId)
        }
        docJson["footers"]?.jsonObject?.forEach { (fId, fVal) ->
            scanStructuralElements(fVal.jsonObject["content"]?.jsonArray, fId)
        }

        if (occurrences.isEmpty()) {
            println("QR PLACEHOLDER '$placeholder' NOT FOUND IN DOC $docId")
            return
        }

        // Reverse order so earlier indices do not shift
        val sortedOccurrences = occurrences.sortedWith(
            compareBy<PlaceholderOccurrence> { it.segmentId ?: "" }.thenByDescending { it.startIndex }
        )

        val requests = buildJsonArray {
            for (occ in sortedOccurrences) {
                addJsonObject {
                    putJsonObject("deleteContentRange") {
                        putJsonObject("range") {
                            if (occ.segmentId != null) put("segmentId", occ.segmentId)
                            put("startIndex", occ.startIndex)
                            put("endIndex", occ.endIndex)
                        }
                    }
                }
                addJsonObject {
                    putJsonObject("insertInlineImage") {
                        putJsonObject("location") {
                            if (occ.segmentId != null) put("segmentId", occ.segmentId)
                            put("index", occ.startIndex)
                        }
                        put("uri", imageUrl)
                        putJsonObject("objectSize") {
                            putJsonObject("height") { put("magnitude", 42.0); put("unit", "PT") }
                            putJsonObject("width") { put("magnitude", 42.0); put("unit", "PT") }
                        }
                    }
                }
            }
        }

        val batchBody = buildJsonObject { put("requests", requests) }.toString()
        val batchReq = HttpRequest.newBuilder()
            .uri(URI.create("https://docs.googleapis.com/v1/documents/$docId:batchUpdate"))
            .header("Authorization", "Bearer $accessToken")
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(batchBody, StandardCharsets.UTF_8))
            .build()
        val updateResp = httpClient.send(batchReq, HttpResponse.BodyHandlers.ofString())
        if (updateResp.statusCode() !in 200..299) {
            println("QR INSERT INLINE IMAGE FAILED (${updateResp.statusCode()}): ${updateResp.body()}")
        }
    }

    private fun formatBranchDisplay(rawBranch: String): String {
        val clean = rawBranch.trim()
        if (clean.isBlank()) return ""
        if (clean.equals("Head Office", ignoreCase = true) || clean.equals("HO", ignoreCase = true)) {
            return "Head Office"
        }
        if (clean.endsWith("Branch", ignoreCase = true)) {
            return clean
        }
        return "$clean Branch"
    }

    private fun buildPlaceholderMap(
        emp: MasterEmployeeData,
        row: BulkLetterRow,
        responsibleBranches: String,
        probationPeriod: String,
        resolvedWef: String,
        effectiveLetterDate: String,
        passcode: String
    ): Map<String, String> {
        val effectiveBranch = row.dBranch?.takeIf { it.isNotBlank() } ?: emp.branch
        val formattedEmpBranch = formatBranchDisplay(emp.branch.ifBlank { effectiveBranch })
        val formattedDestBranch = formatBranchDisplay(row.dBranch?.takeIf { it.isNotBlank() } ?: emp.branch)

        val effectiveDesignation = row.promoTo?.takeIf { it.isNotBlank() } ?: emp.designation
        val effectiveAddress = formatAddressForLetter(row.address?.takeIf { it.isNotBlank() } ?: emp.presentAddress)
        val effectiveDolOrWef = row.dol?.takeIf { it.isNotBlank() }
            ?: emp.dol.takeIf { it.isNotBlank() }
            ?: row.wef?.takeIf { it.isNotBlank() }
            ?: resolvedWef
        val effectiveWef = row.wef?.takeIf { it.isNotBlank() }
            ?: emp.dol.takeIf { it.isNotBlank() }
            ?: resolvedWef
        val interviewDate = BulkLetterService.calculateInterviewDate(emp.doj).ifBlank { emp.doj }

        val amountLong = emp.salary.trim()
            .replace("Rs.", "", ignoreCase = true)
            .replace("rs", "", ignoreCase = true)
            .replace("/-", "")
            .replace(",", "")
            .replace(" ", "")
            .substringBefore(".")
            .toLongOrNull()

        val salaryWordsOnly = if (amountLong != null && amountLong > 0) {
            BulkLetterService.convertToIndianRupeesWords(amountLong)
        } else {
            ""
        }

        val fullSalaryText = if (amountLong != null && amountLong > 0) {
            val formattedNum = BulkLetterService.formatIndianNumber(amountLong)
            "Rs. $formattedNum/- ($salaryWordsOnly)"
        } else {
            emp.salary
        }

        return linkedMapOf(
            "Rs.{11}/-" to fullSalaryText,
            "Rs. {11}/-" to fullSalaryText,
            "Rs.{11}" to fullSalaryText,
            "Rs. {11}" to fullSalaryText,
            "{11}" to fullSalaryText,
            "{12}" to salaryWordsOnly,
            "{1}" to emp.name,
            "{2}" to emp.code,
            "{3}" to emp.department,
            "{4}" to emp.designation.ifBlank { effectiveDesignation },
            "{5}" to formattedEmpBranch,
            "{6}" to formattedDestBranch,
            "{7}" to (row.promoTo?.takeIf { it.isNotBlank() } ?: emp.designation),
            "{8}" to emp.doj,
            "{9}" to effectiveDolOrWef,
            "{10}" to effectiveWef,
            "{13}" to probationPeriod,
            "{14}" to emp.fatherName,
            "{15}" to effectiveAddress,
            "{16}" to emp.mobileNo,
            "{17}" to emp.heShe,
            "{18}" to emp.hisHer,
            "{17_lower}" to emp.heShe.lowercase(),
            "{18_lower}" to emp.hisHer.lowercase(),
            "{19}" to effectiveLetterDate,
            "{20}" to responsibleBranches.ifBlank { formattedEmpBranch },
            "{21}" to interviewDate,
            "{emp_mail}" to emp.email,
            "{wef}" to effectiveWef,
            "{x}" to passcode,
            "{s1}" to (row.s1?.takeIf { it.isNotBlank() } ?: ""),
            "{s2}" to (row.s2?.takeIf { it.isNotBlank() } ?: ""),
            "{s3}" to (row.s3?.takeIf { it.isNotBlank() } ?: "")
        )
    }