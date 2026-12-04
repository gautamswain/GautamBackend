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
        val copyBody = buildJsonObject { put("name", tempTitle) }.toString()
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

            // 1. Replace all standard placeholders (excluding {x} and {x1} so indices don't collide prematurely)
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
                tempQrFileId = uploadPublicTempImage(qrBytes, accessToken)
                if (tempQrFileId != null) {
                    val qrImageUrl = "https://www.googleapis.com/drive/v3/files/$tempQrFileId?alt=media"
                    replacePlaceholderWithQrImage(copiedDocId, "{x1}", qrImageUrl, accessToken)
                }
            }

            // 3. Replace {X} / {x} with passcode text, and clean any leftover {x1} if passcode was blank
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

        val bitMatrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 150, 150, hints)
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

    private fun uploadPublicTempImage(pngBytes: ByteArray, accessToken: String): String? {
        val metadata = buildJsonObject {
            put("name", "temp_qr.png")
            put("mimeType", "image/png")
        }.toString()

        val boundary = "foo_bar_baz"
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
        if (uploadResp.statusCode() !in 200..299) return null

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
        httpClient.send(permReq, HttpResponse.BodyHandlers.ofString())

        return fileId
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
                obj["paragraph"]?.jsonObject?.get("elements")?.jsonArray?.forEach { pEl ->
                    val pObj = pEl.jsonObject
                    val textRun = pObj["textRun"]?.jsonObject
                    val content = textRun?.get("content")?.jsonPrimitive?.contentOrNull
                    val baseStart = pObj["startIndex"]?.jsonPrimitive?.intOrNull
                    if (content != null && baseStart != null) {
                        var searchFrom = 0
                        while (true) {
                            val idx = content.indexOf(placeholder, searchFrom, ignoreCase = true)
                            if (idx < 0) break
                            occurrences.add(
                                PlaceholderOccurrence(
                                    segmentId = segmentId,
                                    startIndex = baseStart + idx,
                                    endIndex = baseStart + idx + placeholder.length
                                )
                            )
                            searchFrom = idx + placeholder.length
                        }
                    }
                }
                obj["table"]?.jsonObject?.get("tableRows")?.jsonArray?.forEach { rowEl ->
                    rowEl.jsonObject["tableCells"]?.jsonArray?.forEach { cellEl ->
                        scanStructuralElements(cellEl.jsonObject["content"]?.jsonArray, segmentId)
                    }
                }
            }
        }

        // Scan main document body
        scanStructuralElements(docJson["body"]?.jsonObject?.get("content")?.jsonArray, null)

        // Scan headers and footers in case {X1} is placed there
        docJson["headers"]?.jsonObject?.forEach { (hId, hVal) ->
            scanStructuralElements(hVal.jsonObject["content"]?.jsonArray, hId)
        }
        docJson["footers"]?.jsonObject?.forEach { (fId, fVal) ->
            scanStructuralElements(fVal.jsonObject["content"]?.jsonArray, fId)
        }

        if (occurrences.isEmpty()) return

        // Process in reverse order (highest startIndex first) so earlier indices do not shift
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
        httpClient.send(batchReq, HttpResponse.BodyHandlers.ofString())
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
        val effectiveDesignation = row.promoTo?.takeIf { it.isNotBlank() } ?: emp.designation
        val effectiveAddress = formatAddressForLetter(row.address?.takeIf { it.isNotBlank() } ?: emp.presentAddress)
        val effectiveDolOrWef = row.dol?.takeIf { it.isNotBlank() }
            ?: row.wef?.takeIf { it.isNotBlank() }
            ?: resolvedWef.ifBlank { emp.dol }
        val interviewDate = BulkLetterService.calculateInterviewDate(emp.doj).ifBlank { emp.doj }

        val amountLong = emp.salary.trim()
            .replace("Rs.", "", ignoreCase = true)
            .replace("rs", "", ignoreCase = true)
            .replace("/-", "")
            .replace(",", "")
            .replace(" ", "")
            .substringBefore(".")
            .toLongOrNull()

        val fullSalaryText = if (amountLong != null && amountLong > 0) {
            val formattedNum = BulkLetterService.formatIndianNumber(amountLong)
            val wordsText = BulkLetterService.convertToIndianRupeesWords(amountLong)
            "Rs. $formattedNum/- ($wordsText)"
        } else {
            emp.salary
        }

        return linkedMapOf(
            "Rs.{11}/-" to fullSalaryText,
            "Rs. {11}/-" to fullSalaryText,
            "Rs.{11}" to fullSalaryText,
            "Rs. {11}" to fullSalaryText,
            "{11}" to fullSalaryText,
            "{1}" to emp.name,
            "{2}" to emp.code,
            "{3}" to emp.department,
            "{4}" to emp.designation.ifBlank { effectiveDesignation },
            "{5}" to emp.branch.ifBlank { effectiveBranch },
            "{6}" to (row.dBranch?.takeIf { it.isNotBlank() } ?: emp.branch),
            "{7}" to (row.promoTo?.takeIf { it.isNotBlank() } ?: emp.designation),
            "{8}" to emp.doj,
            "{9}" to effectiveDolOrWef,
            "{10}" to (row.wef?.takeIf { it.isNotBlank() } ?: resolvedWef),
            "{13}" to probationPeriod,
            "{14}" to emp.fatherName,
            "{15}" to effectiveAddress,
            "{16}" to emp.mobileNo,
            "{17}" to emp.heShe,
            "{18}" to emp.hisHer,
            "{19}" to effectiveLetterDate,
            "{20}" to responsibleBranches.ifBlank { emp.branch },
            "{21}" to interviewDate,
            "{emp_mail}" to emp.email,
            "{wef}" to (row.wef?.takeIf { it.isNotBlank() } ?: resolvedWef),
            "{x}" to passcode
        )
    }
}