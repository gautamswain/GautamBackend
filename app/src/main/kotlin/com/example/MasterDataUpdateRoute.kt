package com.example

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import java.net.HttpURLConnection
import java.sql.Connection

@Serializable
data class MasterDataUpdateRow(
    val code: String,
    val updates: Map<String, String>
)

@Serializable
data class MasterDataUpdateRequest(
    val rows: List<MasterDataUpdateRow>,
    val dryRun: Boolean = false
)

@Serializable
data class FieldDiffItem(
    val column: String,
    val oldValue: String,
    val newValue: String
)

@Serializable
data class RowDiffPreview(
    val code: String,
    val employeeName: String,
    val diffs: List<FieldDiffItem>
)

@Serializable
data class MasterDataUpdateResponse(
    val status: String,
    val dryRun: Boolean,
    val totalRows: Int,
    val updatedRows: Int,
    val previews: List<RowDiffPreview>,
    val errors: List<String> = emptyList()
)

private fun triggerReportMeServiceAsync() {
    CoroutineScope(Dispatchers.IO).launch {
        var reportConn: Connection? = null
        try {
            reportConn = TursoDatabaseService.getConnection()
            if (reportConn != null) {
                ReportMeService.processAndSave(reportConn)
                println("REPORTME SERVICE: reports table updated successfully")
            }
        } catch (e: Exception) {
            println("REPORTME SERVICE ERROR: ${e.message}")
        } finally {
            try { reportConn?.close() } catch (_: Exception) {}
        }
    }
}

private fun executeTursoHttpSql(sql: String, args: List<String> = emptyList()): Pair<Boolean, String> {
    val rawUrl = System.getenv("TURSO_DATABASE_URL")?.trim().orEmpty()
        .ifBlank { "https://adhikarhr-gautamswain.aws-ap-south-1.turso.io" }
    val authToken = System.getenv("TURSO_AUTH_TOKEN")?.trim().orEmpty()
        .ifBlank { throw IllegalStateException("TURSO_AUTH_TOKEN missing") }

    val host = rawUrl
        .removePrefix("jdbc:sqlite:")
        .removePrefix("jdbc:dbeaver:libsql:")
        .removePrefix("libsql://")
        .removePrefix("https://")
        .split("]").first().trim().trimEnd('/')

    val endpoint = "https://$host/v2/pipeline"

    val argsJson = args.joinToString(",") { arg ->
        val escaped = JsonPrimitive(arg).toString()
        """{"type":"text","value":$escaped}"""
    }
    val escapedSql = JsonPrimitive(sql).toString()
    val bodyPayload = """
        {
          "requests": [
            { "type": "execute", "stmt": { "sql": $escapedSql, "args": [$argsJson] } },
            { "type": "close" }
          ]
        }
    """.trimIndent()

    val conn = (java.net.URI(endpoint).toURL().openConnection() as HttpURLConnection).apply {
        requestMethod = "POST"
        connectTimeout = 15000
        readTimeout = 15000
        doOutput = true
        setRequestProperty("Authorization", "Bearer $authToken")
        setRequestProperty("Content-Type", "application/json")
    }

    conn.outputStream.use { it.write(bodyPayload.toByteArray(Charsets.UTF_8)) }
    val code = conn.responseCode
    val resp = try {
        (if (code in 200..299) conn.inputStream else conn.errorStream)
            ?.bufferedReader()?.use { it.readText() } ?: ""
    } catch (_: Exception) { "" }

    val hasSqlError = resp.contains("\"type\":\"error\"") || code !in 200..299
    return (!hasSqlError) to resp
}

fun Route.masterDataUpdateRoutes(dbConnectionProvider: () -> Connection) {
    post("/api/turso/update-masterdata") {
        try {
            val req = call.receive<MasterDataUpdateRequest>()
            if (req.rows.isEmpty()) {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "No update rows provided"))
                return@post
            }

            val conn = dbConnectionProvider()
            if (conn == null) {
                call.respond(HttpStatusCode.InternalServerError, mapOf("error" to "Database connection failed"))
                return@post
            }

            val previews = mutableListOf<RowDiffPreview>()
            val errors = mutableListOf<String>()
            var updatedCount = 0

            try {
                // Inspect valid canonical columns in MasterData
                val validCols = mutableSetOf<String>()
                val colAliasMap = mutableMapOf<String, String>() // lowercase -> actual canonical column name
                conn.createStatement().use { stmt ->
                    stmt.executeQuery("PRAGMA table_info(MasterData)").use { rs ->
                        while (rs.next()) {
                            val col = rs.getString("name")?.trim().orEmpty()
                            if (col.isNotBlank()) {
                                validCols.add(col.lowercase())
                                colAliasMap[col.lowercase()] = col
                            }
                        }
                    }
                }

                val friendlyMap = mapOf(
                    "name" to "employee_name_3",
                    "employee_name" to "employee_name_3",
                    "designation" to "designation_7",
                    "department" to "department_8",
                    "branch" to "branch_name_9",
                    "branch_name" to "branch_name_9",
                    "branchname" to "branch_name_9",
                    "doj" to "doj_in_adhikar_10",
                    "doj_in_adhikar" to "doj_in_adhikar_10",
                    "present_address" to "present_address_11",
                    "permanent_address" to "permanent_address_12",
                    "phone" to "personal_contact_number_14",
                    "contact_no" to "personal_contact_number_14",
                    "contact_no_2" to "contact_no_2_15",
                    "aadhaar" to "aadhar_card_no_16",
                    "pan" to "pan_card_no_17",
                    "bank" to "bank_name_19",
                    "account" to "bank_account_number_20",
                    "account_no" to "bank_account_number_20",
                    "ifsc" to "ifsc_code_bank_branch_name_21",
                    "email" to "email61_personal_52"
                )

                val aMap = mapOf(
                    "a1" to "sl_no_1",
                    "a2" to "sl_no_1",
                    "a3" to "Code_2",
                    "a4" to "employee_name_3",
                    "a5" to "fathers_name_4",
                    "a6" to "gender_5",
                    "a7" to "dob_6",
                    "a8" to "designation_7",
                    "a9" to "department_8",
                    "a10" to "branch_name_9",
                    "a11" to "doj_in_adhikar_10",
                    "a12" to "present_address_11",
                    "a13" to "permanent_address_12",
                    "a14" to "highest_educational_qualification_13",
                    "a15" to "personal_contact_number_14",
                    "a16" to "contact_no_2_15",
                    "a17" to "aadhar_card_no_16",
                    "a18" to "pan_card_no_17",
                    "a19" to "driving_18",
                    "a20" to "bank_name_19",
                    "a21" to "bank_account_number_20",
                    "a22" to "ifsc_code_bank_branch_name_21",
                    "a23" to "esi_no_22",
                    "a24" to "epf_uan_no_23",
                    "a37" to "slary_37",
                    "a48" to "salary_code_47",
                    "a52" to "lender_51",
                    "a53" to "email61_personal_52",
                    "a64" to "salaryhistory63"
                )

                fun resolveColumn(key: String): String? {
                    val k = key.trim().lowercase()
                    if (validCols.contains(k)) return colAliasMap[k]
                    val friendly = friendlyMap[k]
                    if (friendly != null && validCols.contains(friendly.lowercase())) {
                        return colAliasMap[friendly.lowercase()]
                    }
                    val mappedA = aMap[k]
                    if (mappedA != null && validCols.contains(mappedA.lowercase())) {
                        return colAliasMap[mappedA.lowercase()]
                    }
                    return null
                }

                for (row in req.rows) {
                    val cleanCode = row.code.trim()
                    if (cleanCode.isBlank()) {
                        errors.add("Skipped row with blank code")
                        continue
                    }

                    val selectSql = "SELECT * FROM MasterData WHERE UPPER(TRIM(Code_2)) = UPPER(TRIM(?)) OR UPPER(TRIM(id)) = UPPER(TRIM(?)) LIMIT 1"
                    val existingMap = mutableMapOf<String, String>()
                    var empName = cleanCode

                    conn.prepareStatement(selectSql).use { ps ->
                        ps.setString(1, cleanCode)
                        ps.setString(2, cleanCode)
                        ps.executeQuery().use { rs ->
                            if (rs.next()) {
                                val meta = rs.metaData
                                for (i in 1..meta.columnCount) {
                                    val col = meta.getColumnName(i).trim().lowercase()
                                    val v = rs.getString(i)?.trim().orEmpty()
                                    existingMap[col] = v
                                    if (col in setOf("employee_name_3", "name")) {
                                        if (v.isNotBlank()) empName = v
                                    }
                                }
                            }
                        }
                    }

                    if (existingMap.isEmpty()) {
                        errors.add("Employee code '$cleanCode' not found in MasterData")
                        continue
                    }

                    val diffs = mutableListOf<FieldDiffItem>()
                    val validUpdates = mutableMapOf<String, String>()

                    for ((rawCol, rawVal) in row.updates) {
                        val colLower = rawCol.trim().lowercase()
                        if (colLower in setOf("code_2", "a3", "code", "id")) {
                            errors.add("Update blocked for primary identity column '$rawCol' on code '$cleanCode'")
                            continue
                        }

                        val resolvedCol = resolveColumn(rawCol)
                        if (resolvedCol == null || !resolvedCol.matches(Regex("^[a-zA-Z0-9_]+$"))) {
                            errors.add("Unknown or invalid column '$rawCol' for code '$cleanCode'")
                            continue
                        }

                        val oldVal = existingMap[resolvedCol.lowercase()].orEmpty()
                        val newVal = rawVal.trim()

                        if (oldVal != newVal) {
                            diffs.add(FieldDiffItem(column = resolvedCol, oldValue = oldVal, newValue = newVal))
                            validUpdates[resolvedCol] = newVal
                        }
                    }

                    if (diffs.isNotEmpty()) {
                        previews.add(RowDiffPreview(code = cleanCode, employeeName = empName, diffs = diffs))

                        if (!req.dryRun && validUpdates.isNotEmpty()) {
                            val setClause = validUpdates.keys.joinToString(", ") { "\"$it\" = ?" }
                            val updateSql = "UPDATE MasterData SET $setClause WHERE LOWER(TRIM(Code_2)) = LOWER(TRIM(?))"
                            val args = validUpdates.values.toList() + cleanCode
                            val (ok, resp) = executeTursoHttpSql(updateSql, args)
                            if (!ok) {
                                errors.add("Failed to update $cleanCode: $resp")
                            } else {
                                updatedCount++
                            }
                        }
                    }
                }

                conn.close()

                if (!req.dryRun && updatedCount > 0) {
                    triggerReportMeServiceAsync()
                }

                val resp = MasterDataUpdateResponse(
                    status = "success",
                    dryRun = req.dryRun,
                    totalRows = req.rows.size,
                    updatedRows = updatedCount,
                    previews = previews,
                    errors = errors
                )
                call.respond(HttpStatusCode.OK, resp)
            } catch (t: Throwable) {
                try { conn.close() } catch (_: Exception) {}
                t.printStackTrace()
                call.respond(HttpStatusCode.InternalServerError, mapOf("error" to "MasterData update failed: ${t.javaClass.simpleName}: ${t.message}"))
            }
        } catch (t: Throwable) {
            t.printStackTrace()
            call.respond(HttpStatusCode.BadRequest, mapOf("error" to "MasterData update failed: ${t.javaClass.simpleName}: ${t.message}"))
        }
    }
}