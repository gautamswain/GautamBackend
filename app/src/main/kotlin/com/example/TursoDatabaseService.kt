package com.example

import org.slf4j.LoggerFactory
import java.sql.Connection
import java.sql.DriverManager
import java.util.Properties

object TursoDatabaseService {
    private val logger = LoggerFactory.getLogger(TursoDatabaseService::class.java)
    var initErrorLog: String = "NOT_STARTED"
        private set

    private var jdbcUrl: String = ""
    private var authToken: String = ""

    fun init() {
        val envUrl = System.getenv("TURSO_DATABASE_URL")?.trim() ?: ""
        val envToken = System.getenv("TURSO_AUTH_TOKEN")?.trim() ?: ""

        val rawUrl = if (envUrl.isNotBlank()) envUrl else "https://adhikarhr-gautamswain.aws-ap-south-1.turso.io"
        authToken = envToken
        if (authToken.isBlank()) {
            initErrorLog = "TURSO_AUTH_TOKEN missing"
        }

        val cleanUrl = rawUrl
            .removePrefix("jdbc:sqlite:")
            .removePrefix("jdbc:dbeaver:libsql:")
            .removePrefix("libsql://")
            .removePrefix("https://")
            .split("]")
            .first()
            .trim()

        jdbcUrl = "jdbc:dbeaver:libsql:https://$cleanUrl"

        try {
            Class.forName("com.dbeaver.jdbc.driver.libsql.LibSqlDriver")
            if (authToken.isBlank()) {
                logger.warn("Turso driver initialized, but TURSO_AUTH_TOKEN is missing!")
            } else {
                initErrorLog = "INITIALIZED"
                logger.info("Turso driver initialized with host: $cleanUrl")

                getConnection()?.use { conn ->
                    conn.createStatement().use { stmt ->
                        stmt.execute("""
                            CREATE TABLE IF NOT EXISTS ai_prompt_templates (
                                id INTEGER PRIMARY KEY AUTOINCREMENT,
                                category TEXT,
                                sample_prompt TEXT,
                                expected_behavior_or_template TEXT,
                                updated_at TEXT
                            );
                        """.trimIndent())
                        stmt.execute("""
                            CREATE TABLE IF NOT EXISTS ai_interaction_logs (
                                id INTEGER PRIMARY KEY AUTOINCREMENT,
                                user_prompt TEXT,
                                ai_reply TEXT,
                                detected_intent TEXT,
                                status TEXT,
                                created_at TEXT
                            );
                        """.trimIndent())
                    }
                }
            }
        } catch (e: Exception) {
            initErrorLog = "Driver Load Error: ${e.message}"
            logger.error("Failed to load LibSqlDriver: ${e.message}", e)
        }
    }

    fun getConnection(): Connection? {
        return try {
            val props = Properties().apply {
                setProperty("password", authToken)
                setProperty("user", "")
            }
            DriverManager.getConnection(jdbcUrl, props)
        } catch (e: Exception) {
            initErrorLog = "Connection Exec Error: ${e.message}"
            logger.error("Error creating direct Turso connection: ${e.message}", e)
            null
        }
    }

    fun getColumns(): List<String> {
        val conn = getConnection() ?: return listOf("ERROR: Direct Connection is NULL. Log: $initErrorLog")
        val result = mutableListOf<String>()
        try {
            val stmt = conn.createStatement()
            val rsTables = stmt.executeQuery("SELECT name FROM sqlite_master WHERE type='table';")
            while (rsTables.next()) {
                result.add("TABLE: " + rsTables.getString("name"))
            }
            rsTables.close()

            val rsCols = stmt.executeQuery("SELECT * FROM MasterData LIMIT 1;")
            if (rsCols.next()) {
                val metaData = rsCols.metaData
                for (i in 1..metaData.columnCount) {
                    result.add("COL: " + metaData.getColumnName(i))
                }
            }
            rsCols.close()
            stmt.close()
        } catch (e: Exception) {
            logger.error("Error fetching columns: ${e.message}", e)
            result.add("EXCEPTION: ${e.message}")
        } finally {
            try { conn.close() } catch (_: Exception) {}
        }
        return result
    }

    fun getRecordByEmpId(targetEmpId: String): MasterDataDto? {
        val results = searchRecords(targetEmpId)
        return results.firstOrNull()
    }

    fun calculateStatusScore(dto: MasterDataDto): Int {
        return StaffRepository.calculateStatusScore(dto)
    }

    fun searchRecords(query: String): List<MasterDataDto> {
        val conn = getConnection() ?: return emptyList()

        val searchTerms = query.trim().lowercase()
            .split(Regex("\\s+"))
            .filter { it.isNotBlank() }

        val resultList = mutableListOf<MasterDataDto>()

        return try {
            val sql = if (searchTerms.isEmpty()) {
                "SELECT * FROM MasterData ORDER BY ROWID DESC LIMIT 100;"
            } else {
                val conditions = searchTerms.joinToString(" AND ") {
                    "(LOWER(Code_2) LIKE ? OR LOWER(employee_name_3) LIKE ? OR personal_contact_number_14 LIKE ? OR contact_no_2_15 LIKE ? OR LOWER(branch_name_9) LIKE ? OR LOWER(designation_7) LIKE ?)"
                }
                "SELECT * FROM MasterData WHERE $conditions ORDER BY ROWID DESC LIMIT 100;"
            }

            val pstmt = conn.prepareStatement(sql)
            var paramIndex = 1
            if (searchTerms.isNotEmpty()) {
                for (term in searchTerms) {
                    val pattern = "%$term%"
                    repeat(6) {
                        pstmt.setString(paramIndex++, pattern)
                    }
                }
            }

            val rs = pstmt.executeQuery()
            while (rs.next()) {
                resultList.add(StaffRepository.parseMasterDataDto(rs))
            }
            rs.close()
            pstmt.close()
            resultList
        } catch (e: Exception) {
            logger.error("Error searching records for query '$query': ${e.message}", e)
            emptyList()
        } finally {
            try { conn.close() } catch (_: Exception) {}
        }
    }

    fun getActiveStaffByBranch(branchQuery: String): List<MasterDataDto> {
        if (branchQuery.isBlank()) return emptyList()
        val conn = getConnection() ?: return emptyList()
        val resultList = mutableListOf<MasterDataDto>()
        try {
            val sql = "SELECT * FROM MasterData WHERE LOWER(branch_name_9) LIKE ? LIMIT 200;"
            val pstmt = conn.prepareStatement(sql)
            pstmt.setString(1, "%${branchQuery.trim().lowercase()}%")
            val rs = pstmt.executeQuery()
            while (rs.next()) {
                val dto = StaffRepository.parseMasterDataDto(rs)
                if (calculateStatusScore(dto) > 1) {
                    resultList.add(dto)
                }
            }
            rs.close()
            pstmt.close()
        } catch (e: Exception) {
            logger.error("Error fetching active staff by branch: ${e.message}", e)
        } finally {
            try { conn.close() } catch (_: Exception) {}
        }
        return resultList
    }

    fun getActiveStaffByDesignation(designationQuery: String): List<MasterDataDto> {
        if (designationQuery.isBlank()) return emptyList()
        val conn = getConnection() ?: return emptyList()
        val resultList = mutableListOf<MasterDataDto>()
        try {
            val sql = "SELECT * FROM MasterData WHERE LOWER(designation_7) LIKE ? LIMIT 200;"
            val pstmt = conn.prepareStatement(sql)
            pstmt.setString(1, "%${designationQuery.trim().lowercase()}%")
            val rs = pstmt.executeQuery()
            while (rs.next()) {
                val dto = StaffRepository.parseMasterDataDto(rs)
                if (calculateStatusScore(dto) > 1) {
                    resultList.add(dto)
                }
            }
            rs.close()
            pstmt.close()
        } catch (e: Exception) {
            logger.error("Error fetching active staff by designation: ${e.message}", e)
        } finally {
            try { conn.close() } catch (_: Exception) {}
        }
        return resultList
    }

    fun getLast20Records(): List<MasterDataDto> {
        val conn = getConnection() ?: return emptyList()
        val resultList = mutableListOf<MasterDataDto>()

        return try {
            val stmt = conn.createStatement()
            val rs = stmt.executeQuery("SELECT * FROM MasterData ORDER BY ROWID DESC LIMIT 20;")

            while (rs.next()) {
                val dto = StaffRepository.parseMasterDataDto(rs)
                resultList.add(dto)
            }
            rs.close()
            stmt.close()
            resultList
        } catch (e: Exception) {
            logger.error("Error fetching last 20 records: ${e.message}", e)
            emptyList()
        } finally {
            try { conn.close() } catch (_: Exception) {}
        }
    }

    fun getSalaryHistoryByEmpIdLast4(rawEmpId: String): List<SalaryDto> {
        return getSalaryHistoryLast20(rawEmpId)
    }

    fun getSalaryHistoryLast20(rawEmpId: String): List<SalaryDto> {
        val conn = getConnection() ?: return emptyList()
        val cleanEmpId = rawEmpId.trim()
        if (cleanEmpId.length < 4) return emptyList()
        val last4Digits = cleanEmpId.takeLast(4)
        val searchPattern = "%$last4Digits"

        val resultList = mutableListOf<SalaryDto>()
        val sql = "SELECT * FROM SalaryHistory WHERE LOWER(emp_id_2) LIKE LOWER(?) ORDER BY rowid DESC LIMIT 20;"

        try {
            val preparedStatement = conn.prepareStatement(sql)
            preparedStatement.setString(1, searchPattern)
            val rs = preparedStatement.executeQuery()
            while (rs.next()) {
                resultList.add(parseSalaryDto(rs))
            }
            rs.close()
            preparedStatement.close()
            return resultList.reversed()
        } catch (e: Exception) {
            logger.error("Error fetching salary history: ${e.message}", e)
            return emptyList()
        } finally {
            try { conn.close() } catch (_: Exception) {}
        }
    }

    fun getSalaryTableColumns(): List<String> {
        val conn = getConnection() ?: return listOf("ERROR: Connection is NULL")
        val result = mutableListOf<String>()
        try {
            val stmt = conn.createStatement()
            val rsCols = stmt.executeQuery("SELECT * FROM SalaryHistory LIMIT 1;")
            if (rsCols.next()) {
                val metaData = rsCols.metaData
                for (i in 1..metaData.columnCount) {
                    result.add("COL: " + metaData.getColumnName(i))
                }
            } else {
                result.add("SalaryHistory table is empty")
            }
            rsCols.close()
            stmt.close()
        } catch (e: Exception) {
            result.add("EXCEPTION: ${e.message}")
        } finally {
            try { conn.close() } catch (_: Exception) {}
        }
        return result
    }

fun getMaxSalaryHistoryId(): Int {
        val conn = getConnection() ?: return 0
        return try {
            conn.createStatement().use { stmt ->
                stmt.executeQuery("SELECT COALESCE(MAX(CAST(id AS INTEGER)), 0) AS max_id FROM SalaryHistory;").use { rs ->
                    if (rs.next()) rs.getInt("max_id") else 0
                }
            }
        } catch (e: Exception) {
            logger.error("getMaxSalaryHistoryId failed: ${e.message}", e)
            0
        } finally {
            try { conn.close() } catch (_: Exception) {}
        }
    }

    fun getSalaryHistoryIdsByMonth(targetMonth: String): List<SalaryHistoryIdRecord> {
        val conn = getConnection() ?: return emptyList()
        val results = mutableListOf<SalaryHistoryIdRecord>()
        val sql = "SELECT id, emp_id_2, month FROM SalaryHistory WHERE LOWER(TRIM(month)) LIKE LOWER(?);"
        return try {
            conn.prepareStatement(sql).use { pstmt ->
                pstmt.setString(1, "%${targetMonth.trim()}%")
                pstmt.executeQuery().use { rs ->
                    while (rs.next()) {
                        results.add(
                            SalaryHistoryIdRecord(
                                id = rs.getString("id") ?: "",
                                emp_id_2 = rs.getString("emp_id_2") ?: "",
                                month = rs.getString("month") ?: ""
                            )
                        )
                    }
                }
            }
            results
        } catch (e: Exception) {
            logger.error("getSalaryHistoryIdsByMonth failed: ${e.message}", e)
            emptyList()
        } finally {
            try { conn.close() } catch (_: Exception) {}
        }
    }

    fun upsertSalaryHistoryBatch(records: List<SalaryHistoryUpsertItem>): Int {
        if (records.isEmpty()) return 0
        val conn = getConnection() ?: return 0
        val sql = """
            INSERT OR REPLACE INTO SalaryHistory (
                id, slno, month, sl_no_1, emp_id_2, employee_name_3,
                designation_7, department_8, branch_name_9, portfolio_7,
                paid_days_8, basic_da_9, hra_10, conveyance_11,
                medical_allowance_12, education_allowance_13,
                lunch_canteen_allownance_14, special_allowance_15,
                hravariable_39, other_allowance_17, daaosa_40,
                arrears_increment_41, epf55_49, esi56_50,
                professional_tax_22, tds_42, staff_loan_43,
                staff_advance_44, others_45, other_earnings_46,
                gross_earnings_28, gross_deductions_29, net_amount_30,
                status_00, bank_account_number_20,
                ifsc_code_bank_branch_name_21, bank_name_19, backsalarygive
            ) VALUES (
                ?, ?, ?, ?, ?, ?, ?, ?, ?, ?,
                ?, ?, ?, ?, ?, ?, ?, ?, ?, ?,
                ?, ?, ?, ?, ?, ?, ?, ?, ?, ?,
                ?, ?, ?, ?, ?, ?, ?, ?
            );
        """.trimIndent()

        return try {
            var count = 0
            conn.prepareStatement(sql).use { pstmt ->
                for (r in records) {
                    pstmt.setInt(1, r.id)
                    pstmt.setInt(2, r.slno)
                    pstmt.setString(3, r.month)
                    pstmt.setString(4, r.slNo1)
                    pstmt.setString(5, r.empId2)
                    pstmt.setString(6, r.employeeName3)
                    pstmt.setString(7, r.designation7)
                    pstmt.setString(8, r.department8)
                    pstmt.setString(9, r.branchName9)
                    pstmt.setString(10, r.portfolio7)
                    pstmt.setDouble(11, r.paidDays8)
                    pstmt.setDouble(12, r.basicDa9)
                    pstmt.setDouble(13, r.hra10)
                    pstmt.setDouble(14, r.conveyance11)
                    pstmt.setDouble(15, r.medicalAllowance12)
                    pstmt.setDouble(16, r.educationAllowance13)
                    pstmt.setDouble(17, r.lunchCanteenAllowance14)
                    pstmt.setDouble(18, r.specialAllowance15)
                    pstmt.setDouble(19, r.hravariable39)
                    pstmt.setDouble(20, r.otherAllowance17)
                    pstmt.setDouble(21, r.daaosa40)
                    pstmt.setDouble(22, r.arrearsIncrement41)
                    pstmt.setDouble(23, r.epf5549)
                    pstmt.setDouble(24, r.esi5650)
                    pstmt.setDouble(25, r.professionalTax22)
                    pstmt.setDouble(26, r.tds42)
                    pstmt.setDouble(27, r.staffLoan43)
                    pstmt.setDouble(28, r.staffAdvance44)
                    pstmt.setDouble(29, r.others45)
                    pstmt.setDouble(30, r.otherEarnings46)
                    pstmt.setDouble(31, r.grossEarnings28)
                    pstmt.setDouble(32, r.grossDeductions29)
                    pstmt.setDouble(33, r.netAmount30)
                    pstmt.setString(34, r.status00)
                    pstmt.setString(35, r.bankAccountNumber20)
                    pstmt.setString(36, r.ifscCodeBankBranchName21)
                    pstmt.setString(37, r.bankName19)
                    pstmt.setString(38, r.backsalarygive)
                    pstmt.executeUpdate()
                    count++
                }
            }
            count
        } catch (e: Exception) {
            logger.error("upsertSalaryHistoryBatch failed: ${e.message}", e)
            throw e
        } finally {
            try { conn.close() } catch (_: Exception) {}
        }
    }

    fun updateMasterDataSalaryHistoryBatch(updates: List<MasterDataHistoryUpdateItem>): Int {
        if (updates.isEmpty()) return 0
        val conn = getConnection() ?: return 0

        return try {
            val cols = mutableSetOf<String>()
            conn.createStatement().use { stmt ->
                stmt.executeQuery("PRAGMA table_info(MasterData);").use { rs ->
                    while (rs.next()) {
                        cols.add(rs.getString("name").lowercase())
                    }
                }
            }

            val codeCol = listOf("emp_id_2", "code_2", "a3", "code").firstOrNull { cols.contains(it) } ?: "Code_2"
            val histCol = listOf("salaryhistory63", "a64").firstOrNull { cols.contains(it) } ?: "salaryhistory63"
            val sql = "UPDATE MasterData SET \"$histCol\" = ? WHERE UPPER(TRIM(\"$codeCol\")) = UPPER(?);"

            var updated = 0
            conn.prepareStatement(sql).use { pstmt ->
                for (u in updates) {
                    val newHist = u.salaryhistory63.ifBlank { u.a64 }
                    pstmt.setString(1, newHist)
                    pstmt.setString(2, u.code.trim())
                    updated += pstmt.executeUpdate()
                }
            }
            updated
        } catch (e: Exception) {
            logger.error("updateMasterDataSalaryHistoryBatch failed: ${e.message}", e)
            throw e
        } finally {
            try { conn.close() } catch (_: Exception) {}
        }
    }
}