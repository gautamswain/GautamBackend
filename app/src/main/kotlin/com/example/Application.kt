package com.example

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.content.*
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
import io.ktor.server.request.receiveText
import io.ktor.server.request.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondFile
import io.ktor.server.response.respondText
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import kotlinx.serialization.json.*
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
        allowHeader("X-API-Key")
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

        // MCP Server Route with API Key Authentication and Tools
        route("/mcp") {
            intercept(io.ktor.server.application.ApplicationCallPipeline.Plugins) {
                val expectedKey = System.getenv("MCP_API_KEY")?.trim().orEmpty().ifBlank { "GautamKitor_Secure_MCP_2026" }
                val authHeader = call.request.header(HttpHeaders.Authorization)?.trim().orEmpty()
                val xApiKey = call.request.header("X-API-Key")?.trim().orEmpty()

                val providedKey = if (authHeader.startsWith("Bearer ", ignoreCase = true)) {
                    authHeader.removePrefix("Bearer ").trim()
                } else if (authHeader.isNotBlank()) {
                    authHeader
                } else {
                    xApiKey
                }

                if (providedKey != expectedKey) {
                    call.respond(HttpStatusCode.Unauthorized, mapOf("error" to "Unauthorized: Invalid or missing API Key"))
                    finish()
                }
            }

            get {
                call.respondText("GautamKitor MCP Server Active", ContentType.Text.Plain, HttpStatusCode.OK)
            }
            get("/ping_test") {
                call.respondText("GautamKitor MCP Server Active", ContentType.Text.Plain, HttpStatusCode.OK)
            }
            post("/ping_test") {
                call.respond(HttpStatusCode.OK, mapOf("tool" to "ping_test", "status" to "GautamKitor MCP Server Active"))
            }

            // 1. get_database_schema tool
            get("/get_database_schema") {
                val conn = TursoDatabaseService.getConnection()
                if (conn == null) {
                    call.respond(HttpStatusCode.InternalServerError, mapOf("error" to "Database connection failed"))
                    return@get
                }
                try {
                    val schema = mutableMapOf<String, List<String>>()
                    conn.use { c ->
                        c.createStatement().use { stmt ->
                            stmt.executeQuery("SELECT name, sql FROM sqlite_master WHERE type IN ('table', 'view')").use { rs ->
                                while (rs.next()) {
                                    val tableName = rs.getString("name") ?: ""
                                    val cols = mutableListOf<String>()
                                    try {
                                        c.createStatement().use { colStmt ->
                                            colStmt.executeQuery("PRAGMA table_info(\"$tableName\")").use { colRs ->
                                                while (colRs.next()) {
                                                    cols.add(colRs.getString("name") ?: "")
                                                }
                                            }
                                        }
                                    } catch (_: Exception) {}
                                    schema[tableName] = cols
                                }
                            }
                        }
                    }
                    call.respond(HttpStatusCode.OK, mapOf("status" to "success", "schema" to schema))
                } catch (e: Exception) {
                    call.respond(HttpStatusCode.InternalServerError, mapOf("error" to (e.message ?: "Failed to fetch database schema")))
                }
            }

            // 2. run_select_query tool (Read-only SELECT query execution with safety validation)
            post("/run_select_query") {
                try {
                    val bodyText = call.receiveText()
                    val jsonElement = Json.parseToJsonElement(bodyText).jsonObject
                    val sql = jsonElement["sql"]?.jsonPrimitive?.content?.trim().orEmpty()
                    val params = jsonElement["params"]?.jsonArray?.map { it.jsonPrimitive.content } ?: emptyList()

                    val upperSql = sql.uppercase()
                    if (!upperSql.startsWith("SELECT")) {
                        call.respond(HttpStatusCode.BadRequest, mapOf("error" to "Only SELECT queries are allowed"))
                        return@post
                    }

                    val forbidden = listOf("INSERT", "UPDATE", "DELETE", "DROP", "ALTER", "TRUNCATE", "CREATE", "REPLACE")
                    if (forbidden.any { upperSql.contains(it) } || sql.count { it == ';' } > 1) {
                        call.respond(HttpStatusCode.BadRequest, mapOf("error" to "Forbidden query structure or unsafe statements detected"))
                        return@post
                    }

                    val conn = TursoDatabaseService.getConnection()
                    if (conn == null) {
                        call.respond(HttpStatusCode.InternalServerError, mapOf("error" to "Database connection failed"))
                        return@post
                    }

                    val rows = mutableListOf>()
                    conn.use { c ->
                        c.prepareStatement(sql).use { ps ->
                            params.forEachIndexed { idx, p -> ps.setString(idx + 1, p) }
                            ps.executeQuery().use { rs ->
                                val meta = rs.metaData
                                val colCount = meta.columnCount
                                while (rs.next()) {
                                    val rowMap = mutableMapOf<String, String>()
                                    for (i in 1..colCount) {
                                        rowMap[meta.getColumnName(i)] = rs.getString(i) ?: ""
                                    }
                                    rows.add(rowMap)
                                }
                            }
                        }
                    }

                    call.respond(HttpStatusCode.OK, mapOf("status" to "success", "rows" to rows))
                } catch (e: Exception) {
                    call.respond(HttpStatusCode.InternalServerError, mapOf("error" to (e.message ?: "Query execution failed")))
                }
            }

            // 3. read_google_sheet tool
            post("/read_google_sheet") {
                try {
                    val bodyText = call.receiveText()
                    val jsonElement = Json.parseToJsonElement(bodyText).jsonObject
                    val spreadsheetId = jsonElement["spreadsheetId"]?.jsonPrimitive?.content?.trim().orEmpty()
                    val range = jsonElement["range"]?.jsonPrimitive?.content?.trim().orEmpty()

                    if (spreadsheetId.isBlank() || range.isBlank()) {
                        call.respond(HttpStatusCode.BadRequest, mapOf("isError" to true, "error" to "Missing spreadsheetId or range"))
                        return@post
                    }

                    val result = GoogleToolsService.readGoogleSheet(spreadsheetId, range)
                    call.respond(HttpStatusCode.OK, result)
                } catch (e: Exception) {
                    call.respond(HttpStatusCode.InternalServerError, mapOf("isError" to true, "error" to (e.message ?: "Failed to read Google Sheet")))
                }
            }

            // 4. append_google_sheet tool
            post("/append_google_sheet") {
                try {
                    val bodyText = call.receiveText()
                    val jsonElement = Json.parseToJsonElement(bodyText).jsonObject
                    val spreadsheetId = jsonElement["spreadsheetId"]?.jsonPrimitive?.content?.trim().orEmpty()
                    val range = jsonElement["range"]?.jsonPrimitive?.content?.trim().orEmpty()
                    val values = jsonElement["values"]?.jsonArray?.map { it.jsonPrimitive.content } ?: emptyList()

                    if (spreadsheetId.isBlank() || range.isBlank() || values.isEmpty()) {
                        call.respond(HttpStatusCode.BadRequest, mapOf("isError" to true, "error" to "Missing spreadsheetId, range, or values"))
                        return@post
                    }

                    val result = GoogleToolsService.appendGoogleSheet(spreadsheetId, range, values)
                    call.respond(HttpStatusCode.OK, result)
                } catch (e: Exception) {
                    call.respond(HttpStatusCode.InternalServerError, mapOf("isError" to true, "error" to (e.message ?: "Failed to append Google Sheet")))
                }
            }

            // 5. search_hr_emails tool
            post("/search_hr_emails") {
                try {
                    val bodyText = call.receiveText()
                    val jsonElement = Json.parseToJsonElement(bodyText).jsonObject
                    val query = jsonElement["query"]?.jsonPrimitive?.content?.trim().orEmpty()

                    if (query.isBlank()) {
                        call.respond(HttpStatusCode.BadRequest, mapOf("isError" to true, "error" to "Missing query parameter"))
                        return@post
                    }

                    val result = GoogleToolsService.searchHrEmails(query)
                    call.respond(HttpStatusCode.OK, result)
                } catch (e: Exception) {
                    call.respond(HttpStatusCode.InternalServerError, mapOf("isError" to true, "error" to (e.message ?: "Failed to search HR emails")))
                }
            }

            post {
                call.respond(HttpStatusCode.OK, mapOf("tool" to "ping_test", "status" to "GautamKitor MCP Server Active"))
            }
        } // <-- End of route("/mcp")

        // Google Sheets Routes (Restored from pre-a6ad6ee)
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

        // AI Assistant Ask Endpoint
        post("/api/ask") {
            try {
                val bodyText = call.receiveText()
                val req = Json.decodeFromString<AskRequest>(bodyText)
                if (req.question.isBlank()) {
                    call.respond(HttpStatusCode.BadRequest, mapOf("error" to "Question cannot be blank"))
                    return@post
                }
                val response = AiAssistantService.processUserQuestion(req.question)
                call.respond(HttpStatusCode.OK, response)
            } catch (e: Exception) {
                call.respond(HttpStatusCode.InternalServerError, mapOf("error" to (e.message ?: "Failed to process question")))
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
                        matches.add(
                            EmployeeMatchInfo(
                                employeeCode = dto.empId,
                                employeeName = dto.employeeName,
                                designation = dto.designation,
                                branch = dto.branchName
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
                    "totalBranches" to result.totalBranchwiseCount,
                    "totalUniqueCodes" to result.totalUniqueCodes
                ))
            } catch (e: Exception) {
                call.respond(HttpStatusCode.InternalServerError, mapOf("status" to "error", "message" to (e.message ?: e.toString())))
            }
        }
    }
}