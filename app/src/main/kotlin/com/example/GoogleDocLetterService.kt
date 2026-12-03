package com.example

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets

object GoogleDocLetterService {

    private val httpClient: HttpClient = HttpClient.newBuilder().build()
    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Extracts Google Doc file ID from a full Docs/Drive URL or returns raw ID.
     */
    fun extractDocId(rawLink: String): String {
        val trimmed = rawLink.trim()
        if (trimmed.contains("/d/")) {
            return trimmed.substringAfter("/d/").substringBefore("/").substringBefore("?").trim()
        }
        return trimmed
    }

    /**
     * Splits the `templete` column by `~` and returns clean Google Doc IDs.
     */
    fun parseTemplateDocIds(templeteField: String): List<String> {
        return templeteField.split("~")
            .map { extractDocId(it) }
            .filter { it.isNotBlank() }
    }

    /**
     * Copies a template Google Doc, replaces all placeholders ({1}..{21}),
     * puts passcode at {x}, inserts QR code image at {x1}, exports as PDF,
     * and trashes the temporary Google Doc copy.
     */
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
        // 1. Copy the Google Doc template via Drive v3 API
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

        try {
            // 2. Build all replacement pairs ({1}..{21} + {x} passcode)
            val replacements = buildPlaceholderMap(
                emp = emp,
                row = row,
                responsibleBranches = responsibleBranches,
                probationPeriod = probationPeriod,
                resolvedWef = resolvedWef,
                effectiveLetterDate = effectiveLetterDate,
                passcode = passcode
            )

            // 3. Execute batchUpdate replaceAllText for all text placeholders
            val textRequests = buildJsonArray {
                for ((placeholder, value) in replacements) {
                    if (placeholder == "{x}") continue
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

            // 4. Find all {x1} occurrences and replace each with a QR Code image
            replacePlaceholderWithQrCode(copiedDocId, "{x1}", passcode, accessToken)

            // Replace {x} only after {x1} has been removed as an image placeholder.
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
                }
            }.toString()
            val passcodeReq = HttpRequest.newBuilder()
                .uri(URI.create("https://docs.googleapis.com/v1/documents/$copiedDocId:batchUpdate"))
                .header("Authorization", "Bearer $accessToken")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(passcodeRequest, StandardCharsets.UTF_8))
                .build()
            val passcodeResp = httpClient.send(passcodeReq, HttpResponse.BodyHandlers.ofString())
            if (passcodeResp.statusCode() !in 200..299) {
                throw RuntimeException(
                    "Docs passcode replace failed (${passcodeResp.statusCode()}): ${passcodeResp.body()}"
                )
            }

            // 5. Export the populated Google Doc as PDF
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
            // 6. Delete temporary copied Google Doc so Drive stays clean
            val delReq = HttpRequest.newBuilder()
                .uri(URI.create("https://www.googleapis.com/drive/v3/files/$copiedDocId"))
                .header("Authorization", "Bearer $accessToken")
                .DELETE()
                .build()
            val delResp = httpClient.send(delReq, HttpResponse.BodyHandlers.ofString())
            if (delResp.statusCode() !in 200..299) {
                throw IllegalStateException("Drive delete failed (${delResp.statusCode()}): ${delResp.body()}")
            }
        }
    }

    /**
     * Locates `{x1}` indices in the Google Doc (body, headers, footers, tables),
     * deletes `{x1}`, and inserts a 70x70pt QR code image of `passcode`.
     */
    private fun replacePlaceholderWithQrCode(
        docId: String,
        tag: String,
        passcode: String,
        accessToken: String
    ) {
        val getReq = HttpRequest.newBuilder()
            .uri(URI.create("https://docs.googleapis.com/v1/documents/$docId"))
            .header("Authorization", "Bearer $accessToken")
            .GET()
            .build()

        val getResp = httpClient.send(getReq, HttpResponse.BodyHandlers.ofString())
        if (getResp.statusCode() !in 200..299) {
            throw IllegalStateException("Docs fetch failed (${getResp.statusCode()}): ${getResp.body()}")
        }

        val docJson = json.parseToJsonElement(getResp.body()).jsonObject
        data class TagLocation(val segmentId: String?, val startIndex: Int, val endIndex: Int)
        val matches = mutableListOf<TagLocation>()

        fun scanElements(elements: JsonArray?, segmentId: String?) {
            elements ?: return
            for (el in elements) {
                val obj = el.jsonObject
                obj["paragraph"]?.jsonObject?.get("elements")?.jsonArray?.forEach { pe ->
                    val tr = pe.jsonObject["textRun"]?.jsonObject
                    val content = tr?.get("content")?.jsonPrimitive?.content ?: return@forEach
                    val baseStart = pe.jsonObject["startIndex"]?.jsonPrimitive?.intOrNull ?: return@forEach
                    var searchFrom = 0
                    while (true) {
                        val idx = content.indexOf(tag, searchFrom, ignoreCase = true)
                        if (idx == -1) break
                        matches.add(TagLocation(segmentId, baseStart + idx, baseStart + idx + tag.length))
                        searchFrom = idx + tag.length
                    }
                }
                obj["table"]?.jsonObject?.get("tableRows")?.jsonArray?.forEach { row ->
                    row.jsonObject["tableCells"]?.jsonArray?.forEach { cell ->
                        scanElements(cell.jsonObject["content"]?.jsonArray, segmentId)
                    }
                }
            }
        }

        scanElements(docJson["body"]?.jsonObject?.get("content")?.jsonArray, null)
        docJson["headers"]?.jsonObject?.forEach { (segId, headerObj) ->
            scanElements(headerObj.jsonObject["content"]?.jsonArray, segId)
        }
        docJson["footers"]?.jsonObject?.forEach { (segId, footerObj) ->
            scanElements(footerObj.jsonObject["content"]?.jsonArray, segId)
        }

        if (matches.isEmpty()) return

        val encodedData = URLEncoder.encode(passcode, StandardCharsets.UTF_8)
        val qrImageUrl = "https://api.qrserver.com/v1/create-qr-code/?size=200x200&data=$encodedData"

        // Process in reverse index order so earlier document offsets stay valid
        val sortedMatches = matches.sortedByDescending { it.startIndex }
        val requests = buildJsonArray {
            for (loc in sortedMatches) {
                addJsonObject {
                    putJsonObject("deleteContentRange") {
                        putJsonObject("range") {
                            if (loc.segmentId != null) put("segmentId", loc.segmentId)
                            put("startIndex", loc.startIndex)
                            put("endIndex", loc.endIndex)
                        }
                    }
                }
                addJsonObject {
                    putJsonObject("insertInlineImage") {
                        putJsonObject("location") {
                            if (loc.segmentId != null) put("segmentId", loc.segmentId)
                            put("index", loc.startIndex)
                        }
                        put("uri", qrImageUrl)
                        putJsonObject("objectSize") {
                            putJsonObject("height") { put("magnitude", 70.0); put("unit", "PT") }
                            putJsonObject("width") { put("magnitude", 70.0); put("unit", "PT") }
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
        val batchResp = httpClient.send(batchReq, HttpResponse.BodyHandlers.ofString())
        if (batchResp.statusCode() !in 200..299) {
            throw IllegalStateException(
                "Docs QR replacement failed (${batchResp.statusCode()}): ${batchResp.body()}"
            )
        }
    }

    /**
     * Builds exact plain-text replacement map for Google Docs ({1}..{21} + {x}).
     */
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

        val salaryDigits = if (amountLong != null && amountLong > 0) BulkLetterService.formatIndianNumber(amountLong) else emp.salary
        val salaryWords = if (amountLong != null && amountLong > 0) BulkLetterService.convertToIndianRupeesWords(amountLong) else ""

        return linkedMapOf(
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
            "{11}" to salaryDigits,
            "{12}" to salaryWords,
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