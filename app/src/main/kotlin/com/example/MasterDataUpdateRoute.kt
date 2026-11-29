package com.example

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.serialization.Serializable
import java.sql.Connection

@Serializable
data class MasterDataUpdateRow(
    val code: String,
    val updates: Map<String, String>
)

@Serializable
data class MasterDataUpdateRequest(
    val rows: List<MasterDataUpdateRow>,
    val dryRun: Boolean = true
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

fun Route.masterDataUpdateRoutes(dbConnectionProvider: () -> Connection) {
    post("/api/turso/update-masterdata") {
        try {
            val req = call.receive<MasterDataUpdateRequest>()
            if (req.rows.isEmpty()) {
                call.respond(HttpStatusCode.BadRequest, mapOf("error" to "No update rows provided"))
                return@post
            }

            val conn = dbConnectionProvider()
            val previews = mutableListOf<RowDiffPreview>()
            val errors = mutableListOf<String>()
            var updatedCount = 0

            try {
                // Inspect valid columns in MasterData
                val validCols = mutableSetOf<String>()
                val colAliasMap = mutableMapOf<String, String>() // friendly -> actual column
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

                // Map friendly names
                val friendlyMap = mapOf(
                    "name" to listOf("employee_name_3", "a4", "name"),
                    "designation" to listOf("designation_7", "a8", "designation"),
                    "department" to listOf("department_8", "a9", "department"),
                    "branch" to listOf("branch_name_9", "a10", "branch", "branchname"),
                    "phone" to listOf("personal_contact_number_14", "a15", "contact_no"),
                    "email" to listOf("email61_personal_52", "a53", "email"),
                    "pan" to listOf("pan_card_no_17", "a18", "pan"),
                    "aadhaar" to listOf("aadhar_card_no_16", "a17", "aadhaar"),
                    "bank" to listOf("bank_name_19", "a20", "bank"),
                    "account" to listOf("bank_account_number_20", "a21", "account_no"),
                    "ifsc" to listOf("ifsc_code_bank_branch_name_21", "a22", "ifsc")
                )

                fun resolveColumn(key: String): String? {
                    val k = key.trim().lowercase()
                    if (validCols.contains(k)) return colAliasMap[k]
                    val candidates = friendlyMap[k]
                    if (candidates != null) {
                        for (cand in candidates) {
                            if (validCols.contains(cand)) return colAliasMap[cand]
                        }
                    }
                    return null
                }

                if (!req.dryRun) {
                    conn.autoCommit = false
                }

                for (row in req.rows) {
                    val cleanCode = row.code.trim()
                    if (cleanCode.isBlank()) {
                        errors.add("Skipped row with blank code")
                        continue
                    }

                    // Query existing row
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
                                    if (col in setOf("employee_name_3", "a4", "name")) {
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
                        // Block changes to Code_2 / a3 / id
                        if (colLower in setOf("code_2", "a3", "code", "id", "sl_no_1", "a1", "a2")) {
                            errors.add("Update blocked for primary identity column '$rawCol' on code '$cleanCode'")
                            continue
                        }

                        val resolvedCol = resolveColumn(rawCol)
                        if (resolvedCol == null) {
                            errors.add("Unknown column '$rawCol' for code '$cleanCode'")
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
                            val setClause = validUpdates.keys.joinToString(", ") { "$it = ?" }
                            val updateSql = "UPDATE MasterData SET $setClause WHERE UPPER(TRIM(Code_2)) = UPPER(TRIM(?)) OR UPPER(TRIM(id)) = UPPER(TRIM(?))"
                            conn.prepareStatement(updateSql).use { ps ->
                                var idx = 1
                                for (v in validUpdates.values) {
                                    ps.setString(idx++, v)
                                }
                                ps.setString(validUpdates.size + 1, cleanCode)
                                ps.setString(validUpdates.size + 2, cleanCode)
                                ps.executeUpdate()
                            }
                            updatedCount++
                        }
                    }
                }

                if (!req.dryRun) {
                    conn.commit()
                    conn.autoCommit = true
                    // Refresh reports table in background
                    ReportMeService.triggerAsync()
                }
                conn.close()

                val resp = MasterDataUpdateResponse(
                    status = "success",
                    dryRun = req.dryRun,
                    totalRows = req.rows.size,
                    updatedRows = updatedCount,
                    previews = previews,
                    errors = errors
                )
                call.respond(HttpStatusCode.OK, resp)
            } catch (e: Exception) {
                if (!req.dryRun) {
                    try { conn.rollback(); conn.autoCommit = true } catch (_: Exception) {}
                }
                try { conn.close() } catch (_: Exception) {}
                e.printStackTrace()
                call.respond(HttpStatusCode.InternalServerError, mapOf("error" to (e.localizedMessage ?: e.message ?: "MasterData update failed")))
            }
        } catch (e: Exception) {
            e.printStackTrace()
            call.respond(HttpStatusCode.BadRequest, mapOf("error" to (e.localizedMessage ?: "Invalid update request payload")))
        }
    }
}