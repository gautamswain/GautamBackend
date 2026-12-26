package com.example

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import java.net.HttpURLConnection
import java.net.URI
import java.sql.Connection
import java.sql.ResultSet

@Serializable
data class BranchSummaryReportItem(
    val branchName: String,
    val clusterManagerCount: Int,
    val areaManagerCount: Int,
    val branchManagerCount: Int,
    val assistantBranchManagerCount: Int,
    val seniorCreditOfficerCount: Int,
    val creditOfficerCount: Int,
    val staffList: List<MasterDataDto>
)

@Serializable
data class HeadOfficeDeptReportItem(
    val departmentName: String,
    val deptRank: Int,
    val totalStaffCount: Int,
    val staffList: List<MasterDataDto>
)

@Serializable
data class FieldChangeDetail(
    val field: String,
    val oldSalaryValue: String,
    val newMasterValue: String
)

@Serializable
data class SalaryMasterChangeItem(
    val empId: String,
    val empName: String,
    val sourceGroup: String, // "1f", "1g", or "1d"
    val lastSalaryId: String,
    val lastSalaryMonth: String,
    val changedFields: List<String>, // e.g. ["Designation", "Branch"]
    val changes: List<FieldChangeDetail>
)

@Serializable
data class ReportResult(
    val status: String,
    val idRecord: String,
    val totalMasterRecords: Int = 0,
    val totalUniqueCodes: Int,
    val codes: List<String>,
    val totalMasterActive: Int = 0,
    val masterActiveCodes: List<String> = emptyList(),
    val totalCommonCodes: Int = 0,
    val commonCodes: List<String> = emptyList(),
    val totalLeftSalaryCodes: Int = 0,
    val leftSalaryCodes: List<String> = emptyList(),
    val totalRecentJoinedCodes: Int = 0,
    val recentJoinedCodes: List<String> = emptyList(),
    val totalBranchwiseCount: Int = 0,
    val branchwiseCodes: List<BranchSummaryReportItem> = emptyList(),
    val totalHeadOfficeDeptCount: Int = 0,
    val headOfficeCodes: List<HeadOfficeDeptReportItem> = emptyList(),
    val totalSalaryMasterChangesCount: Int = 0,
    val salaryMasterChanges: List<SalaryMasterChangeItem> = emptyList()
)

object ReportMeService {

    // Compact JSON: Khali ("") fields JSON re lekha heba nahi + a1..a67 short keys use haba
    private val compactJson = Json {
        encodeDefaults = false
        ignoreUnknownKeys = true
    }

    @Volatile
    private var isRunning = false

    @Volatile
    private var rerunRequested = false

    fun triggerAsync() {
        if (isRunning) {
            rerunRequested = true
            return
        }
        isRunning = true

        Thread {
            try {
                do {
                    rerunRequested = false
                    var conn: Connection? = null
                    try {
                        conn = TursoDatabaseService.getConnection()
                        if (conn != null) {
                            processAndSave(conn)
                            println("REPORTME SERVICE: reports updated successfully")
                        }
                    } catch (e: Exception) {
                        println("REPORTME SERVICE ERROR: ${e.message}")
                    } finally {
                        try { conn?.close() } catch (_: Exception) {}
                    }
                } while (rerunRequested)
            } finally {
                isRunning = false
            }
        }.start()
    }

    fun getTotalMasterRecords(conn: Connection): Int {
        var count = 0
        conn.createStatement().use { stmt ->
            try {
                val rs = stmt.executeQuery("SELECT COUNT(*) FROM MasterData")
                if (rs.next()) {
                    count = rs.getInt(1)
                }
                rs.close()
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
        return count
    }

    fun last_two_month_all_code(conn: Connection): List<String> {
        val uniqueCodes = mutableSetOf<String>()
        val query = "SELECT month, emp_id_2 FROM SalaryHistory ORDER BY rowid DESC LIMIT 3000"

        conn.createStatement().use { stmt ->
            val rs = stmt.executeQuery(query)
            val allRows = mutableListOf<Pair<String, String>>()

            while (rs.next()) {
                val month = rs.getString(1) ?: ""
                val empId = rs.getString(2) ?: ""
                allRows.add(Pair(month, empId))
            }
            rs.close()

            val distinctMonths = allRows.map { it.first }.filter { it.isNotBlank() }.distinct().take(2)

            for (row in allRows) {
                val month = row.first
                val empId = row.second
                if (month in distinctMonths && empId.isNotBlank() && empId != "0") {
                    uniqueCodes.add(empId.trim())
                }
            }
        }
        return uniqueCodes.toList()
    }

    fun Master_Active(conn: Connection): List<String> {
        val activeCodes = mutableSetOf<String>()
        conn.createStatement().use { stmt ->
            try {
                val query = "SELECT Code_2 FROM MasterData WHERE emp_status_35 = '1' OR emp_status_35 = 1"
                val rs = stmt.executeQuery(query)
                while (rs.next()) {
                    val code = rs.getString(1) ?: ""
                    if (code.isNotBlank() && code != "0") {
                        activeCodes.add(code.trim())
                    }
                }
                rs.close()
            } catch (_: Exception) {
                try {
                    val rs = stmt.executeQuery("SELECT Code_2 FROM MasterData")
                    while (rs.next()) {
                        val code = rs.getString(1) ?: ""
                        if (code.isNotBlank() && code != "0") {
                            activeCodes.add(code.trim())
                        }
                    }
                    rs.close()
                } catch (_: Exception) {}
            }
        }
        return activeCodes.toList()
    }

    fun Sal_Mast_Common(list1a: List<String>, list1b: List<String>): List<String> {
        val setB = list1b.toSet()
        return list1a.filter { it in setB }.distinct()
    }

    fun Left_Salary(list1a: List<String>, list1b: List<String>): List<String> {
        val setB = list1b.toSet()
        return list1a.filter { it !in setB }.distinct()
    }

    fun Recent_Joined(list1a: List<String>, list1b: List<String>): List<String> {
        val setA = list1a.toSet()
        return list1b.filter { it !in setA }.distinct()
    }

    // 1f (Branchwise) & 1g (Head Office) — 100% Dynamic from BranchDetails & Designation tables
    fun Branchwisedata(conn: Connection, activeCodes: List<String>): Pair<List<BranchSummaryReportItem>, List<HeadOfficeDeptReportItem>> {
        val activeSet = activeCodes.map { it.trim().uppercase() }.toSet()

        fun normalizeName(name: String): String {
            return name.trim().lowercase().replace(Regex("\\s+"), " ")
        }

        // 1. Load exact official branch names dynamically from BranchDetails
        val branchInfoMap = mutableMapOf<String, Pair<Int, String>>()
        conn.createStatement().use { branchStmt ->
            try {
                val branchRs = branchStmt.executeQuery("SELECT * FROM BranchDetails")
                while (branchRs.next()) {
                    val slnoVal = (branchRs.getString(2) ?: "").trim().toIntOrNull() ?: 9999
                    val bName = (branchRs.getString(4) ?: "").trim()
                    if (bName.isNotBlank()) {
                        branchInfoMap[normalizeName(bName)] = Pair(slnoVal, bName)
                    }
                }
                branchRs.close()
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }

        // 2. Load exact official Designations & Departments dynamically from Designation table
        data class DesigMeta(val slno: Int, val officialDesig: String, val shtcode: String)
        val desigMap = mutableMapOf<String, DesigMeta>()
        val deptMap = mutableMapOf<String, Pair<Int, String>>() // normalizedDept -> Pair(rank, officialDeptName)
        var nextDeptRank = 1

        conn.createStatement().use { desigStmt ->
            try {
                val rs = desigStmt.executeQuery("SELECT * FROM Designation")
                val meta = rs.metaData
                val colNames = (1..meta.columnCount).map {
                    (meta.getColumnLabel(it) ?: meta.getColumnName(it) ?: "").lowercase()
                }

                fun getSafe(vararg candidates: String, fallbackIdx: Int): String {
                    for (c in candidates) {
                        val idx = colNames.indexOf(c.lowercase())
                        if (idx != -1) return (rs.getString(idx + 1) ?: "").trim()
                    }
                    return if (fallbackIdx <= meta.columnCount) (rs.getString(fallbackIdx) ?: "").trim() else ""
                }

                while (rs.next()) {
                    val slnoVal = getSafe("slno", "Designationslno", fallbackIdx = 2).toIntOrNull() ?: 9999
                    val desigName = getSafe("designation", fallbackIdx = 3)
                    val deptName = getSafe("department", fallbackIdx = 6)
                    val shtCode = getSafe("shtcode", fallbackIdx = 7).uppercase()

                    if (desigName.isNotBlank()) {
                        desigMap[normalizeName(desigName)] = DesigMeta(slnoVal, desigName, shtCode)
                    }
                    if (deptName.isNotBlank()) {
                        val normDept = normalizeName(deptName)
                        if (!deptMap.containsKey(normDept)) {
                            deptMap[normDept] = Pair(nextDeptRank++, deptName)
                        }
                    }
                }
                rs.close()
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }

        val groupedByBranch = mutableMapOf<String, MutableList<Pair<DesigMeta, MasterDataDto>>>()
        val branchSlnoLookup = mutableMapOf<String, Int>()
        val groupedByHoDept = mutableMapOf<Pair<Int, String>, MutableList<MasterDataDto>>()

        // 3. Process MasterData active staff — strictly matched against DB tables only
        conn.createStatement().use { empStmt ->
            val seenIds = mutableSetOf<String>()
            try {
                val empRs = empStmt.executeQuery("SELECT * FROM MasterData")
                while (empRs.next()) {
                    val rawDto = StaffRepository.parseMasterDataDto(empRs)
                    val empId = rawDto.empId.trim()
                    val empIdUpper = empId.uppercase()

                    if (!activeSet.contains(empIdUpper) || empId.isBlank() || empId == "0" || !seenIds.add(empIdUpper)) {
                        continue
                    }

                    val desNorm = normalizeName(rawDto.designation)
                    val deptNorm = normalizeName(rawDto.department)
                    val branchNorm = normalizeName(rawDto.branchName)

                    val last24SalaryHistory = rawDto.salaryHistory
                        .split("~")
                        .filter { it.isNotBlank() }
                        .takeLast(24)
                        .joinToString("~")

                    val dto = rawDto.copy(salaryHistory = last24SalaryHistory)

                    if (branchNorm == "head office") {
                        // 1g: Strict match against Designation table's departments
                        val deptKey = deptMap[deptNorm]
                        if (deptKey == null) {
                            println("REPORTME SKIP (1g Dept not in Designation table): $empId -> dept='${rawDto.department}'")
                            continue
                        }
                        groupedByHoDept.getOrPut(deptKey) { mutableListOf() }.add(dto)
                    } else {
                        // 1f: Strict match against BranchDetails & Designation tables
                        val branchMeta = branchInfoMap[branchNorm]
                        if (branchMeta == null) {
                            println("REPORTME SKIP (1f Branch not in BranchDetails): $empId -> branch='${rawDto.branchName}'")
                            continue
                        }

                        val desigMeta = desigMap[desNorm]
                        if (desigMeta == null) {
                            println("REPORTME SKIP (1f Designation not in Designation table): $empId -> desig='${rawDto.designation}'")
                            continue
                        }

                        val slno = branchMeta.first
                        val officialBranchName = branchMeta.second
                        branchSlnoLookup[officialBranchName] = slno

                        groupedByBranch.getOrPut(officialBranchName) { mutableListOf() }
                            .add(Pair(desigMeta, dto))
                    }
                }
                empRs.close()
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }

        // 4a. 1f Final Branch List (Sorted by Branch slno & Designation slno)
        val finalBranchSummaryList = groupedByBranch.entries
            .sortedBy { branchSlnoLookup[it.key] ?: 9999 }
            .map { (branchName, staffWithMeta) ->
                val sortedPairs = staffWithMeta.sortedBy { it.first.slno }
                val sortedStaffList = sortedPairs.map { it.second }

                BranchSummaryReportItem(
                    branchName = branchName,
                    clusterManagerCount = sortedPairs.count { it.first.shtcode == "CM" || normalizeName(it.first.officialDesig).contains("cluster manager") },
                    areaManagerCount = sortedPairs.count { it.first.shtcode in setOf("AM", "SAM") || normalizeName(it.first.officialDesig).contains("area manager") },
                    branchManagerCount = sortedPairs.count { it.first.shtcode in setOf("BM", "SBM", "BI") || normalizeName(it.first.officialDesig).contains("branch manager") || normalizeName(it.first.officialDesig) == "branch incharge" },
                    assistantBranchManagerCount = sortedPairs.count { it.first.shtcode == "ABM" || normalizeName(it.first.officialDesig).contains("assistant branch manager") },
                    seniorCreditOfficerCount = sortedPairs.count { it.first.shtcode == "SCO" || normalizeName(it.first.officialDesig).contains("senior credit officer") },
                    creditOfficerCount = sortedPairs.count { it.first.shtcode == "CO" || normalizeName(it.first.officialDesig) == "credit officer" },
                    staffList = sortedStaffList
                )
            }

        // 4b. 1g Final Head Office Department List (Sorted by department rank, staff sorted by numeric salary_code_47 ascending)
        val finalHeadOfficeDeptList = groupedByHoDept.entries
            .sortedBy { it.key.first }
            .map { (deptPair, staffList) ->
                val sortedStaffList = staffList.sortedBy { emp ->
                    emp.a48.replace(Regex("[^0-9.]"), "").toDoubleOrNull() ?: Double.MAX_VALUE
                }

                HeadOfficeDeptReportItem(
                    departmentName = deptPair.second,
                    deptRank = deptPair.first,
                    totalStaffCount = sortedStaffList.size,
                    staffList = sortedStaffList
                )
            }

        return Pair(finalBranchSummaryList, finalHeadOfficeDeptList)
    }

    /**
     * 1h: Gets each employee's last Salary ID (from 1f, 1g, and 1d), fetches their last
     * salary details from SalaryHistory, compares Designation, Department, and Branch against
     * MasterData, and returns only records where at least one of those 3 fields changed.
     */
    fun compareLastSalaryWithMasterAndBuildChanges(
        conn: Connection,
        branchList1f: List<BranchSummaryReportItem>,
        hoList1g: List<HeadOfficeDeptReportItem>,
        leftSalaryCodes1d: List<String>
    ): List<SalaryMasterChangeItem> {
        fun norm(v: String): String = v.trim().lowercase().replace(Regex("\\s+"), " ")

        // 1. Collect unique staff DTOs from 1f, 1g, and 1d (tagged with sourceGroup)
        val staffCandidates = linkedMapOf<String, Pair<String, MasterDataDto>>()

        for (branchItem in branchList1f) {
            for (dto in branchItem.staffList) {
                val code = dto.empId.trim().uppercase()
                if (code.isNotBlank() && code != "0" && !staffCandidates.containsKey(code)) {
                    staffCandidates[code] = Pair("1f", dto)
                }
            }
        }

        for (hoItem in hoList1g) {
            for (dto in hoItem.staffList) {
                val code = dto.empId.trim().uppercase()
                if (code.isNotBlank() && code != "0" && !staffCandidates.containsKey(code)) {
                    staffCandidates[code] = Pair("1g", dto)
                }
            }
        }

        val leftCodesSet = leftSalaryCodes1d
            .map { it.trim().uppercase() }
            .filter { it.isNotBlank() && it != "0" && !staffCandidates.containsKey(it) }
            .toSet()

        if (leftCodesSet.isNotEmpty()) {
            conn.createStatement().use { stmt ->
                try {
                    val rs = stmt.executeQuery("SELECT * FROM MasterData")
                    while (rs.next()) {
                        val dto = StaffRepository.parseMasterDataDto(rs)
                        val code = dto.empId.trim().uppercase()
                        if (code in leftCodesSet && !staffCandidates.containsKey(code)) {
                            staffCandidates[code] = Pair("1d", dto)
                        }
                    }
                    rs.close()
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
        }

        if (staffCandidates.isEmpty()) return emptyList()

        // 2. Load SalaryHistory records indexed by Salary ID and latest row by emp_id_2
        data class SalarySnapshot(
            val salaryId: String,
            val empId: String,
            val month: String,
            val designation: String,
            val department: String,
            val branch: String
        )

        val salaryByIdMap = mutableMapOf<String, SalarySnapshot>()
        val latestSalaryByEmpMap = mutableMapOf<String, SalarySnapshot>()

        conn.createStatement().use { stmt ->
            try {
                val rs = stmt.executeQuery("SELECT rowid, * FROM SalaryHistory ORDER BY rowid ASC")
                val meta = rs.metaData
                val colCount = meta.columnCount

                fun findColIndex(vararg candidates: String): Int {
                    for (c in candidates) {
                        val target = c.lowercase()
                        for (i in 1..colCount) {
                            val name = (meta.getColumnLabel(i) ?: meta.getColumnName(i) ?: "").lowercase()
                            if (name == target || name.contains(target)) return i
                        }
                    }
                    return -1
                }

                val idxId     = findColIndex("id", "slno", "salary_id", "rowid")
                val idxEmpId  = findColIndex("emp_id_2", "emp_id", "code_2", "code")
                val idxMonth  = findColIndex("month")
                val idxDesig  = findColIndex("designation_7", "designation", "desig")
                val idxDept   = findColIndex("department_8", "department", "dept")
                val idxBranch = findColIndex("branch_name_9", "branch_name", "branch")

                fun safeCell(rs: ResultSet, idx: Int): String =
                    if (idx > 0) (rs.getString(idx) ?: "").trim() else ""

                while (rs.next()) {
                    val salId = safeCell(rs, idxId)
                    val empId = safeCell(rs, idxEmpId).uppercase()
                    val snap = SalarySnapshot(
                        salaryId = salId,
                        empId = empId,
                        month = safeCell(rs, idxMonth),
                        designation = safeCell(rs, idxDesig),
                        department = safeCell(rs, idxDept),
                        branch = safeCell(rs, idxBranch)
                    )
                    if (salId.isNotBlank()) {
                        salaryByIdMap[salId] = snap
                    }
                    if (empId.isNotBlank() && empId != "0") {
                        latestSalaryByEmpMap[empId] = snap
                    }
                }
                rs.close()
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }

        // 3. Compare Designation, Department & Branch against the last Salary record
        val changeItems = mutableListOf<SalaryMasterChangeItem>()

        for ((empCode, sourceAndDto) in staffCandidates) {
            val (sourceGroup, dto) = sourceAndDto
            val lastSalaryIdFromMaster = dto.salaryHistory
                .split("~")
                .map { it.trim() }
                .lastOrNull { it.isNotBlank() } ?: ""

            val lastSal = (if (lastSalaryIdFromMaster.isNotBlank()) salaryByIdMap[lastSalaryIdFromMaster] else null)
                ?: latestSalaryByEmpMap[empCode]
                ?: continue

            val effectiveSalaryId = lastSalaryIdFromMaster.ifBlank { lastSal.salaryId }

            val masterDesig = dto.designation.trim()
            val masterDept = dto.department.trim()
            val masterBranch = dto.branchName.trim()

            val fieldChanges = mutableListOf<FieldChangeDetail>()

            if (lastSal.designation.isNotBlank() && norm(lastSal.designation) != norm(masterDesig)) {
                fieldChanges.add(
                    FieldChangeDetail(
                        field = "Designation",
                        oldSalaryValue = lastSal.designation,
                        newMasterValue = masterDesig
                    )
                )
            }

            if (lastSal.department.isNotBlank() && norm(lastSal.department) != norm(masterDept)) {
                fieldChanges.add(
                    FieldChangeDetail(
                        field = "Department",
                        oldSalaryValue = lastSal.department,
                        newMasterValue = masterDept
                    )
                )
            }

            if (lastSal.branch.isNotBlank() && norm(lastSal.branch) != norm(masterBranch)) {
                fieldChanges.add(
                    FieldChangeDetail(
                        field = "Branch",
                        oldSalaryValue = lastSal.branch,
                        newMasterValue = masterBranch
                    )
                )
            }

            if (fieldChanges.isNotEmpty()) {
                changeItems.add(
                    SalaryMasterChangeItem(
                        empId = empCode,
                        empName = dto.employeeName.trim(),
                        sourceGroup = sourceGroup,
                        lastSalaryId = effectiveSalaryId,
                        lastSalaryMonth = lastSal.month,
                        changedFields = fieldChanges.map { it.field },
                        changes = fieldChanges
                    )
                )
            }
        }

        return changeItems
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

        val url = URI(endpoint).toURL()
        val conn = (url.openConnection() as HttpURLConnection).apply {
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

    fun generateAndSaveReport(conn: Connection, x: String, y: String, fieldName: String = "a") {
        val allowedCols = setOf("a", "b", "c", "d", "e", "f", "g", "h", "i")
        if (fieldName !in allowedCols) return

        try {
            var exists = false
            var colExists = false
            conn.createStatement().use { stmt ->
                stmt.executeQuery("PRAGMA table_info(reports)").use { rs ->
                    while (rs.next()) {
                        if (rs.getString("name").equals(fieldName, ignoreCase = true)) {
                            colExists = true
                            break
                        }
                    }
                }
            }
            conn.prepareStatement("SELECT COUNT(*) FROM reports WHERE id = ?").use { checkStmt ->
                checkStmt.setString(1, x)
                checkStmt.executeQuery().use { rs ->
                    if (rs.next()) exists = rs.getInt(1) > 0
                }
            }

            if (!colExists) {
                executeTursoHttpSql("ALTER TABLE reports ADD COLUMN $fieldName TEXT", emptyList())
            }

            val (ok, resp) = if (exists) {
                executeTursoHttpSql("UPDATE reports SET $fieldName = ? WHERE id = ?", listOf(y, x))
            } else {
                executeTursoHttpSql("INSERT INTO reports (id, cr, $fieldName) VALUES (?, 'm', ?)", listOf(x, y))
            }

            if (ok) {
                println("REPORTME SAVE OK: id=$x, col=$fieldName, len=${y.length}")
            } else {
                println("REPORTME SAVE ERROR (id=$x, col=$fieldName): $resp")
            }
        } catch (e: Exception) {
            println("REPORTME SAVE ERROR (id=$x, col=$fieldName): ${e.message}")
            e.printStackTrace()
        }
    }

    fun generateAndSaveReport(conn: Connection): ReportResult = processAndSave(conn)

    fun processAndSave(conn: Connection): ReportResult {
        val x = "1" // 1 no record

        val totalMasterCount = getTotalMasterRecords(conn)

        // 1a
        val codesList = last_two_month_all_code(conn)
        generateAndSaveReport(conn, x, compactJson.encodeToString(codesList), "a")

        // 1b
        val activeList = Master_Active(conn)
        generateAndSaveReport(conn, x, compactJson.encodeToString(activeList), "b")

        // 1c
        val commonList = Sal_Mast_Common(codesList, activeList)
        generateAndSaveReport(conn, x, compactJson.encodeToString(commonList), "c")

        // 1d
        val leftSalaryList = Left_Salary(codesList, activeList)
        generateAndSaveReport(conn, x, compactJson.encodeToString(leftSalaryList), "d")

        // 1e
        val recentJoinedList = Recent_Joined(codesList, activeList)
        generateAndSaveReport(conn, x, compactJson.encodeToString(recentJoinedList), "e")

        // 1f (Branchwise compact JSON) & 1g (Head Office Department-wise compact JSON)
        val (bList, hList) = Branchwisedata(conn, activeList)
        generateAndSaveReport(conn, x, compactJson.encodeToString(bList), "f")
        generateAndSaveReport(conn, x, compactJson.encodeToString(hList), "g")

        // 1h: Salary vs MasterData Changes
        val salaryChangesList = compareLastSalaryWithMasterAndBuildChanges(conn, bList, hList, leftSalaryList)
        generateAndSaveReport(conn, x, compactJson.encodeToString(salaryChangesList), "h")

        return ReportResult(
            status = "success",
            idRecord = x,
            totalMasterRecords = totalMasterCount,
            totalUniqueCodes = codesList.size,
            codes = codesList,
            totalMasterActive = activeList.size,
            masterActiveCodes = activeList,
            totalCommonCodes = commonList.size,
            commonCodes = commonList,
            totalLeftSalaryCodes = leftSalaryList.size,
            leftSalaryCodes = leftSalaryList,
            totalRecentJoinedCodes = recentJoinedList.size,
            recentJoinedCodes = recentJoinedList,
            totalBranchwiseCount = bList.size,
            branchwiseCodes = bList,
            totalHeadOfficeDeptCount = hList.size,
            headOfficeCodes = hList,
            totalSalaryMasterChangesCount = salaryChangesList.size,
            salaryMasterChanges = salaryChangesList
        )
    }
}