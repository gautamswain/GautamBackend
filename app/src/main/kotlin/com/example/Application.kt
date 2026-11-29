package com.example

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.content.*
import io.ktor.http.ContentDisposition
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.callloging.CallLogging
import io.ktor.server.plugins.compression.*
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.cors.routing.CORS
import io.ktor.server.request.path
import io.ktor.server.request.receive
import io.ktor.server.request.receiveMultipart
import io.ktor.server.response.respond
import io.ktor.server.response.respondFile
import io.ktor.server.response.respondText
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import org.slf4j.event.Level
import com.example.routes.employeeRoutes
import java.io.File
import java.time.LocalDate

private const val DEFAULT_COLOR_PALETTE = "0xFFD8BFD8-0xFFE6E6FA-0xFF332F21-0xFFFBFAE2-0xFF80D8FF-0xFF000080-0xFF000080-0xFF8BC34A-0xFF80D8FF-0xFF000080-0xFF000080"

fun main() {
    val port = System.getenv("PORT")?.toIntOrNull() ?: 8080
    embeddedServer(Netty, port = port, host = "0.0.0.0", module = Application::module).start(wait = true)
}

fun Application.module() {
    // 1. Turso Database Connection Initialize
    TursoDatabaseService.init()

    install(CallLogging) {
        level = Level.INFO
        filter { call -> call.request.path().startsWith("/") }
    }

    install(Compression) {
        gzip { priority = 1.0 }
    }

    install(ContentNegotiation) {
        json(
            kotlinx.serialization.json.Json {
                encodeDefaults = false
                ignoreUnknownKeys = true
            }
        )
    }

    // CORS Configuration
    install(CORS) {
        anyHost()
        allowHeader(HttpHeaders.ContentType)
        allowHeader(HttpHeaders.Authorization)
        allowMethod(HttpMethod.Get)
        allowMethod(HttpMethod.Post)
        allowMethod(HttpMethod.Put)
        allowMethod(HttpMethod.Delete)
    }

    // Google Drive Service Initialization using Environment Variables
    val clientId = System.getenv("GOOGLE_CLIENT_ID") ?: ""
    val clientSecret = System.getenv("GOOGLE_CLIENT_SECRET") ?: ""
    val refreshToken = System.getenv("GOOGLE_REFRESH_TOKEN") ?: ""
    val driveService = GoogleDriveService(clientId, clientSecret, refreshToken)

    configureRouting()

    routing {
        // HTML ପେଜ୍ ସିଧାସଳଖ ସର୍ଭରରୁ ଲୋଡ୍ ହେବ
        get("/") {
            val file = File("IndexReport.html")
            if (file.exists()) {
                call.respondFile(file)
            } else {
                call.respondText("IndexReport.html not found on server directory.")
            }
        }
        letterIssueRouting()
        branchDetailsUpdateRouting()
        newJoiningRouting()
        employeeVerificationRoute()
        commentsQueueRoute() 
        currentStaffReportRouting()
        employeeRoutes()
        letterCodeRoutes { last4Digits, _ ->
            val matches = mutableListOf<EmployeeMatchInfo>()
            val conn = TursoDatabaseService.getConnection()
            if (conn != null) {
                try {
                    val sql = "SELECT * FROM MasterData WHERE UPPER(TRIM(Code_2)) LIKE '%' || ?"
                    val pstmt = conn.prepareStatement(sql)
                    pstmt.setString(1, last4Digits.trim())
                    val rs = pstmt.executeQuery()
                    while (rs.next()) {
                        val dto = StaffRepository.parseMasterDataDto(rs)
                        val code = dto.empId.ifBlank { dto.id }

                        var letterSub: String? = null
                        var letterStat: String? = null
                        try {
                            val emailStmt = conn.prepareStatement("SELECT subject, status FROM letteremail WHERE UPPER(TRIM(code)) = UPPER(TRIM(?)) ORDER BY rowid DESC LIMIT 1")
                            emailStmt.setString(1, code)
                            val emailRs = emailStmt.executeQuery()
                            if (emailRs.next()) {
                                letterSub = emailRs.getString("subject")
                                letterStat = emailRs.getString("status")
                            }
                            emailRs.close()
                            emailStmt.close()
                        } catch (_: Exception) {}

                        matches.add(
                            EmployeeMatchInfo(
                                employeeCode = code,
                                employeeName = dto.employeeName,
                                designation = dto.designation.ifBlank { null },
                                branch = dto.branchName.ifBlank { null },
                                letterSubject = letterSub,
                                letterStatus = letterStat
                            )
                        )
                    }
                    rs.close()
                    pstmt.close()
                } catch (e: Exception) {
                    e.printStackTrace()
                } finally {
                    try { conn.close() } catch (_: Exception) {}
                }
            }
            matches
        }
        salarySlipRoutes { TursoDatabaseService.getConnection() ?: throw IllegalStateException("DB connection failed") }
        authRoutes { TursoDatabaseService.getConnection() ?: throw IllegalStateException("DB connection failed") }
        adminLoginControlRoutes { TursoDatabaseService.getConnection() ?: throw IllegalStateException("DB connection failed") }
        kycVerificationRoutes { TursoDatabaseService.getConnection() ?: throw IllegalStateException("DB connection failed") }
        masterDataUpdateRoutes { TursoDatabaseService.getConnection() ?: throw IllegalStateException("DB connection failed") }

        reportMeRouting { TursoDatabaseService.getConnection() }

        get("/api/run-reportme") {
            val conn = TursoDatabaseService.getConnection()
            if (conn == null) {
                call.respond(HttpStatusCode.InternalServerError, mapOf("status" to "error", "message" to "DB connection failed"))
                return@get
            }
            try {
                val result = conn.use { c -> ReportMeService.processAndSave(c) }
                call.respond(HttpStatusCode.OK, mapOf(
                    "status" to result.status,
                    "totalHeadOfficeDepts" to result.totalHeadOfficeDeptCount,
                    "totalBranches" to result.totalBranchwiseCount
                ))
            } catch (e: Exception) {
                call.respond(HttpStatusCode.InternalServerError, mapOf("status" to "error", "message" to (e.localizedMessage ?: "Error")))
            }
        }
        
        // SalaryRoutes.kt ର ବ୍ୟାଚ୍ ସାଲାରୀ ରୁଟ୍ ଏଠାରେ ରେଜିଷ୍ଟର୍ କରାଗଲା
        configureSalaryRoutes()

        // Test Drive Upload Endpoint
        get("/upload-test") {
            try {
                val tempFile = File.createTempFile("test_upload", ".txt").apply {
                    writeText("হ্যালো Ktor Google Drive Integration with OAuth!")
                }
                val uploadResult = driveService.uploadFile(tempFile, "text/plain")
                call.respondText("File Uploaded Successfully!\nResponse: $uploadResult")
            } catch (e: Exception) {
                call.respondText("Upload Failed: ${e.localizedMessage}")
            }
        }

        // 2. Turso DB Routes
        route("/api/turso") {
            get("/columns") {
                call.respond(mapOf("columns" to TursoDatabaseService.getColumns()))
            }

            get("/salary-columns") {
                call.respond(mapOf("columns" to TursoDatabaseService.getSalaryTableColumns()))
            }

            // UPDATED: reports table ra 1f (a1..a67 compact JSON) direct return kariba
            get("/branch-summary") {
                val conn = TursoDatabaseService.getConnection()
                if (conn == null) {
                    call.respond(HttpStatusCode.InternalServerError, mapOf("error" to "Database connection failed"))
                    return@get
                }
                try {
                    conn.use { c ->
                        c.createStatement().use { stmt ->
                            val rs = stmt.executeQuery("SELECT f FROM reports WHERE id = '1'")
                            val jsonStr = if (rs.next()) rs.getString("f") ?: "[]" else "[]"
                            rs.close()
                            call.respondText(jsonStr, ContentType.Application.Json)
                        }
                    }
                } catch (e: Exception) {
                    call.respond(HttpStatusCode.InternalServerError, mapOf("error" to (e.localizedMessage ?: "Unknown error")))
                }
            }

            // NEW: reports table ra 1g (Head Office Department-wise compact JSON)
            get("/head-office") {
                val conn = TursoDatabaseService.getConnection()
                if (conn == null) {
                    call.respond(HttpStatusCode.InternalServerError, mapOf("error" to "Database connection failed"))
                    return@get
                }
                try {
                    conn.use { c ->
                        c.createStatement().use { stmt ->
                            val rs = stmt.executeQuery("SELECT g FROM reports WHERE id = '1'")
                            val jsonStr = if (rs.next()) rs.getString("g") ?: "[]" else "[]"
                            rs.close()
                            call.respondText(jsonStr, ContentType.Application.Json)
                        }
                    }
                } catch (e: Exception) {
                    call.respond(HttpStatusCode.InternalServerError, mapOf("error" to (e.localizedMessage ?: "Unknown error")))
                }
            }

            get("/record/{empId}") {
                val empId = call.parameters["empId"]
                if (empId.isNullOrBlank()) {
                    call.respond(HttpStatusCode.BadRequest, mapOf("error" to "Missing empId parameter"))
                } else {
                    TursoDatabaseService.getRecordByEmpId(empId)?.let { call.respond(it) }
                        ?: call.respond(HttpStatusCode.NotFound, mapOf("error" to "Record not found for empId: $empId"))
                }
            }

            get("/salary-by-id/{id}") {
                val idParam = call.parameters["id"]
                if (idParam.isNullOrBlank()) {
                    call.respond(HttpStatusCode.BadRequest, mapOf("error" to "Missing id parameter"))
                    return@get
                }

                val conn = TursoDatabaseService.getConnection()
                if (conn == null) {
                    call.respond(HttpStatusCode.InternalServerError, mapOf("error" to "Database connection failed"))
                    return@get
                }

                try {
                    val preparedStatement = conn.prepareStatement("SELECT * FROM SalaryHistory WHERE id = ? OR sl_no_1 = ?")
                    preparedStatement.setString(1, idParam.trim())
                    preparedStatement.setString(2, idParam.trim())
                    val rs = preparedStatement.executeQuery()

                    var foundDto: SalaryDto? = null
                    if (rs.next()) {
                        foundDto = parseSalaryDto(rs)
                    }

                    rs.close()
                    preparedStatement.close()
                    conn.close()

                    if (foundDto != null) {
                        call.respond(foundDto)
                    } else {
                        call.respond(HttpStatusCode.NotFound, mapOf("error" to "Salary record not found for ID: $idParam"))
                    }
                } catch (e: Exception) {
                    call.respond(HttpStatusCode.InternalServerError, mapOf("error" to (e.localizedMessage ?: "Unknown error")))
                }
            }

            get("/search") {
                val rawQuery = call.request.queryParameters["query"] 
                    ?: call.request.queryParameters["name"]

                if (rawQuery.isNullOrBlank()) {
                    call.respond(HttpStatusCode.BadRequest, mapOf("error" to "Missing search parameter"))
                    return@get
                }

                val query = rawQuery.trim().replace(Regex("\\s+"), " ")
                val lowerQuery = query.lowercase()

                val rawResults: List<MasterDataDto> = when {
                    lowerQuery.startsWith("br ") -> {
                        val branchTerm = query.substring(3).trim()
                        TursoDatabaseService.getActiveStaffByBranch(branchTerm)
                    }
                    lowerQuery.startsWith("dg ") -> {
                        val designationTerm = query.substring(3).trim()
                        TursoDatabaseService.getActiveStaffByDesignation(designationTerm)
                    }
                    lowerQuery.startsWith("ls") -> {
                        TursoDatabaseService.getLast20Records()
                    }
                    else -> {
                        TursoDatabaseService.searchRecords(query)
                    }
                }

                val sortedResults = rawResults.sortedBy { dto ->
                    TursoDatabaseService.calculateStatusScore(dto)
                }

                call.respond(sortedResults)
            }

            get("/salary-history/{empId}") {
                val empId = call.parameters["empId"]
                if (empId.isNullOrBlank()) {
                    call.respond(HttpStatusCode.BadRequest, mapOf("error" to "Missing empId parameter"))
                } else {
                    val salaryRecords = TursoDatabaseService.getSalaryHistoryByEmpIdLast4(empId)
                    if (salaryRecords.isNotEmpty()) {
                        call.respond(salaryRecords)
                    } else {
                        call.respond(
                            HttpStatusCode.NotFound, 
                            mapOf("error" to "No salary history found matching last 4 digits of $empId")
                        )
                    }
                }
            }
        }

        // 3. Google Drive Report Upload Routes
        route("/api/drive") {
            get("/upload-branch-summary-report") {
                try {
                    val fileName = GoogleDriveReportService.uploadBranchSummaryReport()
                    call.respond(HttpStatusCode.OK, mapOf("status" to "success", "fileName" to fileName))
                } catch (e: Exception) {
                    call.respond(HttpStatusCode.InternalServerError, mapOf("status" to "error", "message" to (e.localizedMessage ?: "Unknown error")))
                }
            }

            post("/upload-branch-summary-report") {
                try {
                    val fileName = GoogleDriveReportService.uploadBranchSummaryReport()
                    call.respond(HttpStatusCode.OK, mapOf("status" to "success", "fileName" to fileName))
                } catch (e: Exception) {
                    call.respond(HttpStatusCode.InternalServerError, mapOf("status" to "error", "message" to (e.localizedMessage ?: "Unknown error")))
                }
            }

            get("/upload-staff-status-report") {
                try {
                    val fileName = GoogleDriveReportService.uploadStaffStatusReport()
                    call.respond(HttpStatusCode.OK, mapOf("status" to "success", "fileName" to fileName))
                } catch (e: Exception) {
                    call.respond(HttpStatusCode.InternalServerError, mapOf("status" to "error", "message" to (e.localizedMessage ?: "Unknown error")))
                }
            }

            post("/upload-staff-status-report") {
                try {
                    val fileName = GoogleDriveReportService.uploadStaffStatusReport()
                    call.respond(HttpStatusCode.OK, mapOf("status" to "success", "fileName" to fileName))
                } catch (e: Exception) {
                    call.respond(HttpStatusCode.InternalServerError, mapOf("status" to "error", "message" to (e.localizedMessage ?: "Unknown error")))
                }
            }

            get("/staff-files/{empCode}") {
                val empCode = call.parameters["empCode"]
                if (empCode.isNullOrBlank()) {
                    call.respond(HttpStatusCode.BadRequest, mapOf("error" to "Missing empCode"))
                    return@get
                }
                try {
                    val files = GoogleDriveReportService.listStaffFiles(empCode)
                    call.respond(files)
                } catch (e: Exception) {
                    call.respond(HttpStatusCode.InternalServerError, mapOf("error" to (e.localizedMessage ?: "Unknown error")))
                }
            }

            post("/staff-files/{empCode}/upload") {
                val empCode = call.parameters["empCode"]
                if (empCode.isNullOrBlank()) {
                    call.respond(HttpStatusCode.BadRequest, mapOf("error" to "Missing empCode"))
                    return@post
                }
                try {
                    var fileName = "uploaded_file"
                    var mimeType = "application/octet-stream"
                    var fileBytes = byteArrayOf()

                    call.receiveMultipart().forEachPart { part ->
                        when (part) {
                            is PartData.FileItem -> {
                                fileName = part.originalFileName ?: "uploaded_file"
                                mimeType = part.contentType?.toString() ?: "application/octet-stream"
                                fileBytes = part.streamProvider().readBytes()
                            }
                            else -> {}
                        }
                        part.dispose()
                    }

                    if (fileBytes.isEmpty()) {
                        call.respond(HttpStatusCode.BadRequest, mapOf("error" to "No file uploaded"))
                        return@post
                    }

                    val result = GoogleDriveReportService.uploadStaffFile(empCode, fileName, mimeType, fileBytes)
                    call.respond(HttpStatusCode.OK, result)
                } catch (e: Exception) {
                    call.respond(HttpStatusCode.InternalServerError, mapOf("error" to (e.localizedMessage ?: "Upload failed")))
                }
            }

            get("/download/{fileId}") {
                val fileId = call.parameters["fileId"]
                if (fileId.isNullOrBlank()) {
                    call.respond(HttpStatusCode.BadRequest, mapOf("error" to "Missing fileId"))
                    return@get
                }
                try {
                    val (name, mimeType, bytes) = GoogleDriveReportService.downloadStaffFile(fileId)
                    call.response.headers.append(HttpHeaders.ContentDisposition, ContentDisposition.Attachment.withParameter(ContentDisposition.Parameters.FileName, name).toString())
                    call.respondBytes(bytes, ContentType.parse(mimeType))
                } catch (e: Exception) {
                    call.respond(HttpStatusCode.InternalServerError, mapOf("error" to (e.localizedMessage ?: "Download failed")))
                }
            }
        }

        // 4. Google Sheets Routes
        get("/api/combined-data") {
            val rawData = GoogleSheetsBackendService.readCell("Sheet1!A15")
            val fallback = "~1#1#4#No Data Found#(24-10-2026-Saturday) -> Today^0~1~2~3~4~5~6~7~8~9~10^ଆଜିର ବିବରଣୀ ଉପଲବ୍ଧ ନାହିଁ।^$DEFAULT_COLOR_PALETTE"
            call.respondText(if (!rawData.isNullOrBlank()) rawData else fallback)
        }

        get("/api/reminders") {
            val rawData = GoogleSheetsBackendService.readCell("Sheet1!A2") ?: "1#1#3#Maha Ashtami#(19-10-2026-Monday) -> Today~"
            call.respond(parseRemindersFromRawString(rawData))
        }

        get("/api/moon-phase") {
            val rawData = GoogleSheetsBackendService.readCell("Sheet1!A3") ?: "0~1~2~3~4~5~6~7~8~9~10~11~12~13~14~15~15~15~15~15"
            call.respond(MoonPhaseResponse(rawMnData = rawData))
        }

        get("/api/today-description") {
            val date = LocalDate.now().toString()
            val sheetDesc = GoogleSheetsBackendService.readCell("Sheet1!A4")
            val desc = if (!sheetDesc.isNullOrBlank()) sheetDesc else GeminiService.generateText("Today's date is $date. Briefly describe today's significance according to the Odia calendar in 2 simple sentences in Odia.")
            call.respond(DayDescriptionResponse(date = date, description = desc))
        }

        // 5. Gemini AI Routes
        route("/api/chat") {
            get {
                val prompt = call.request.queryParameters["prompt"] ?: "Hello Gemini"
                call.respond(GeminiResponse(reply = GeminiService.generateText(prompt)))
            }
            post {
                val req = call.receive<GeminiRequest>()
                call.respond(GeminiResponse(reply = GeminiService.generateText(req.prompt)))
            }
        }

        // Multi-turn Conversational HR Assistant Route
        post("/api/ai-assistant") {
            try {
                val req = call.receive<AiAssistantRequest>()
                val res = GeminiService.generateAiAssistantResponse(req)
                call.respond(res)
            } catch (e: Exception) {
                call.respond(HttpStatusCode.InternalServerError, AiAssistantResponse(reply = "Error: ${e.localizedMessage ?: "Unknown error"}"))
            }
        }

        // AI Assistant Admin & Training Endpoints
        get("/api/ai-unrecognized") {
            val conn = TursoDatabaseService.getConnection()
            if (conn == null) {
                call.respond(HttpStatusCode.InternalServerError, mapOf("error" to "Database connection failed"))
                return@get
            }
            try {
                val list = mutableListOf<Map<String, Any>>()
                conn.createStatement().use { stmt ->
                    val rs = stmt.executeQuery("SELECT id, user_prompt, ai_reply, detected_intent, status, created_at FROM ai_interaction_logs WHERE status = 'UNRECOGNIZED' ORDER BY id DESC LIMIT 50;")
                    while (rs.next()) {
                        list.add(
                            mapOf(
                                "id" to rs.getInt("id"),
                                "user_prompt" to (rs.getString("user_prompt") ?: ""),
                                "ai_reply" to (rs.getString("ai_reply") ?: ""),
                                "detected_intent" to (rs.getString("detected_intent") ?: ""),
                                "status" to (rs.getString("status") ?: ""),
                                "created_at" to (rs.getString("created_at") ?: "")
                            )
                        )
                    }
                    rs.close()
                }
                conn.close()
                call.respond(list)
            } catch (e: Exception) {
                try { conn.close() } catch (_: Exception) {}
                call.respond(HttpStatusCode.InternalServerError, mapOf("error" to (e.localizedMessage ?: "Unknown error")))
            }
        }

        post("/api/ai-teach") {
            try {
                val req = call.receive<AiTeachRequest>()
                val conn = TursoDatabaseService.getConnection()
                if (conn == null) {
                    call.respond(HttpStatusCode.InternalServerError, mapOf("error" to "Database connection failed"))
                    return@post
                }

                conn.use { c ->
                    c.prepareStatement("INSERT INTO ai_prompt_templates (category, sample_prompt, expected_behavior_or_template, updated_at) VALUES (?, ?, ?, ?)").use { ps ->
                        ps.setString(1, req.category)
                        ps.setString(2, req.samplePrompt)
                        ps.setString(3, req.expectedTemplate)
                        ps.setString(4, java.time.LocalDateTime.now().toString())
                        ps.execute()
                    }

                    if (req.logId != null) {
                        c.prepareStatement("UPDATE ai_interaction_logs SET status = 'RESOLVED' WHERE id = ?").use { ps ->
                            ps.setInt(1, req.logId)
                            ps.execute()
                        }
                    }
                }

                call.respond(HttpStatusCode.OK, mapOf("status" to "success", "message" to "Template learned and log resolved successfully"))
            } catch (e: Exception) {
                call.respond(HttpStatusCode.InternalServerError, mapOf("error" to (e.localizedMessage ?: "Teach failed")))
            }
        }

        // 6. Add Event Route
        post("/api/add-event") {
            var date = ""; var event = ""; var type = 2
            call.receiveMultipart().forEachPart { part ->
                if (part is PartData.FormItem) {
                    when (part.name) {
                        "date" -> date = part.value
                        "event" -> event = part.value
                        "type" -> type = part.value.toIntOrNull() ?: 2
                    }
                }
                part.dispose()
            }
            val status = if (GoogleSheetsBackendService.appendEventToSheet(type, date, event)) {
                HttpStatusCode.OK to "success"
            } else {
                HttpStatusCode.InternalServerError to "error"
            }
            call.respond(status.first, mapOf("status" to status.second))
        }
    }
}