package com.example

import io.ktor.http.*
import kotlinx.serialization.Serializable
import java.sql.Connection
import java.sql.ResultSet
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth

@Serializable
data class AttendanceVerifyInput(
    val code: String = "",
    val name: String = "",
    val designation: String = "",
    val department: String = "",
    val branch: String = "",
    val lender: String = "",
    val doj: String = ""
)

@Serializable
data class AttendanceVerifySingleResult(
    val code: String,
    val salary: String = "",
    val mismatches: List<String> = emptyList(),
    val salaryHistory: String = "",
    val saltier: String = "",
    val presentDays: Int = 0,
    val weeklyOff: Int = 0,
    val holidays: Int = 0,
    val totalPaidDays: Int = 0
)

@Serializable
data class AttendanceVerifyResponse(
    val results: List<AttendanceVerifySingleResult>
)

data class MonthlyAttendanceDays(
    val presentDays: Int,
    val weeklyOff: Int,
    val holidays: Int,
    val totalPaidDays: Int
)

object AttendanceVerifyService {
    private fun parseAnyDate(raw: String?): LocalDate? {
        val clean = raw?.trim().orEmpty()
        if (clean.isBlank()) return null
        val formatters = listOf(
            java.time.format.DateTimeFormatter.ofPattern("dd-MM-yyyy"),
            java.time.format.DateTimeFormatter.ofPattern("d-M-yyyy"),
            java.time.format.DateTimeFormatter.ofPattern("MM-dd-yyyy"),
            java.time.format.DateTimeFormatter.ofPattern("M-d-yyyy"),
            java.time.format.DateTimeFormatter.ofPattern("dd/MM/yyyy"),
            java.time.format.DateTimeFormatter.ofPattern("MM/dd/yyyy"),
            java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd"),
            java.time.format.DateTimeFormatter.ofPattern("dd-MMM-yyyy", java.util.Locale.ENGLISH),
            java.time.format.DateTimeFormatter.ofPattern("d-MMM-yyyy", java.util.Locale.ENGLISH)
        )
        for (fmt in formatters) {
            try {
                return LocalDate.parse(clean.take(10), fmt)
            } catch (_: Exception) {}
        }
        try {
            return LocalDate.parse(clean.take(10))
        } catch (_: Exception) {}
        return null
    }

    private fun calculateAttendanceFromDoj(
        year: Int,
        month: Int,
        rawDoj: String?,
        holidayDates: Set<LocalDate>
    ): MonthlyAttendanceDays {
        val ym = YearMonth.of(year, month)
        val monthStart = ym.atDay(1)
        val monthEnd = ym.atEndOfMonth()

        val parsedDoj = parseAnyDate(rawDoj)
        val effectiveStart = when {
            parsedDoj == null || parsedDoj.isBefore(monthStart) -> monthStart
            parsedDoj.isAfter(monthEnd) -> return MonthlyAttendanceDays(0, 0, 0, 0)
            else -> parsedDoj
        }

        var presentDays = 0
        var weeklyOff = 0
        var holidayCount = 0

        var d = effectiveStart
        while (!d.isAfter(monthEnd)) {
            when {
                d.dayOfWeek == DayOfWeek.SUNDAY -> weeklyOff++
                d in holidayDates -> holidayCount++
                else -> presentDays++
            }
            d = d.plusDays(1)
        }

        return MonthlyAttendanceDays(
            presentDays = presentDays,
            weeklyOff = weeklyOff,
            holidays = holidayCount,
            totalPaidDays = presentDays + weeklyOff + holidayCount
        )
    }

    private fun datesMatch(inputDoj: String, dbDoj: String): Boolean {
        val inClean = inputDoj.trim()
        val dbClean = dbDoj.trim()
        if (inClean.isBlank() || dbClean.isBlank()) return true
        if (inClean == dbClean) return true

        val date1 = parseAnyDate(inClean)
        val date2 = parseAnyDate(dbClean)

        if (date1 != null && date2 != null) {
            if (date1 == date2) return true
        }

        val parts = inClean.split(Regex("[-/]"))
        if (parts.size == 3 && parts[0].length <= 2 && parts[1].length <= 2 && parts[2].length == 4) {
            val swapped = "${parts[1]}-${parts[0]}-${parts[2]}"
            val dateSwapped = parseAnyDate(swapped)
            if (dateSwapped != null && date2 != null && dateSwapped == date2) {
                return true
            }
        }

        return false
    }

    private fun formatShortMonth(raw: String): String {
        val clean = raw.trim()
        if (clean.isBlank()) return ""
        if (Regex("^[A-Za-z]{3}-\\d{4}$").matches(clean) || clean.startsWith("M", ignoreCase = true)) {
            return clean
        }

        val formatters = listOf(
            java.time.format.DateTimeFormatter.ofPattern("dd-MM-yyyy"),
            java.time.format.DateTimeFormatter.ofPattern("d-M-yyyy"),
            java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd"),
            java.time.format.DateTimeFormatter.ofPattern("dd/MM/yyyy"),
            java.time.format.DateTimeFormatter.ofPattern("d/M/yyyy"),
            java.time.format.DateTimeFormatter.ofPattern("dd-MMM-yyyy", java.util.Locale.ENGLISH),
            java.time.format.DateTimeFormatter.ofPattern("d-MMM-yyyy", java.util.Locale.ENGLISH),
            java.time.format.DateTimeFormatter.ofPattern("MMM dd yyyy HH:mm:ss", java.util.Locale.ENGLISH)
        )
        for (fmt in formatters) {
            try {
                val parsed = LocalDate.parse(clean.take(10), fmt)
                return parsed.format(java.time.format.DateTimeFormatter.ofPattern("MMM-yyyy", java.util.Locale.ENGLISH))
            } catch (_: Exception) {}
        }

        val monthNames = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")
        val yearMatch = Regex("\\b20\\d{2}\\b").find(clean)
        val monthMatch = monthNames.firstOrNull { clean.contains(it, ignoreCase = true) }
        if (yearMatch != null && monthMatch != null) {
            val properMonth = monthMatch.lowercase().replaceFirstChar { it.titlecase(java.util.Locale.ENGLISH) }
            return "$properMonth-${yearMatch.value}"
        }

        return clean
    }

    private fun fetchSaltier(conn: Connection, designation: String, department: String = ""): String {
        val clean = designation.trim()
        if (clean.isBlank()) return ""
        try {
            val sql = """
                SELECT saltier FROM Designation 
                WHERE UPPER(TRIM(designation)) = UPPER(TRIM(?)) OR UPPER(TRIM(shtcode)) = UPPER(TRIM(?))
                ORDER BY CASE WHEN UPPER(TRIM(department)) = UPPER(TRIM(?)) THEN 0 ELSE 1 END
                LIMIT 1
            """.trimIndent()
            conn.prepareStatement(sql).use { ps ->
                ps.setString(1, clean)
                ps.setString(2, clean)
                ps.setString(3, department.trim())
                ps.executeQuery().use { rs ->
                    if (rs.next()) {
                        return rs.getString(1)?.trim().orEmpty()
                    }
                }
            }
        } catch (_: Exception) {}
        return ""
    }

    private fun fetchLastThreeSalaryHistory(conn: Connection, codes: List<String>): Map<String, String> {
        if (codes.isEmpty()) return emptyMap()
        val inClause = codes.joinToString(",") { "?" }
        val sql = """
            SELECT slno, month, emp_id_2, designation_7, branch_name_9, gross_earnings_28, gross_deductions_29, net_amount_30, status_00
            FROM SalaryHistory
            WHERE UPPER(TRIM(emp_id_2)) IN ($inClause)
            ORDER BY CAST(slno AS INTEGER) DESC, rowid DESC
        """.trimIndent()

        val recordsByEmp = mutableMapOf<String, MutableList<String>>()

        try {
            conn.prepareStatement(sql).use { ps ->
                codes.forEachIndexed { idx, code ->
                    ps.setString(idx + 1, code.trim().uppercase())
                }
                ps.executeQuery().use { rs ->
                    while (rs.next()) {
                        val empId = (rs.getString("emp_id_2") ?: "").trim().uppercase()
                        if (empId.isNotBlank()) {
                            val rawMonth = (rs.getString("month") ?: "").trim()
                            val shortMonth = formatShortMonth(rawMonth)
                            val desig = (rs.getString("designation_7") ?: "").trim()
                            val branch = (rs.getString("branch_name_9") ?: "").trim()
                            val grossEarn = (rs.getString("gross_earnings_28") ?: "").trim()
                            val grossDed = (rs.getString("gross_deductions_29") ?: "").trim()
                            val netAmt = (rs.getString("net_amount_30") ?: "").trim()
                            val status = (rs.getString("status_00") ?: "").trim()

                            val formatted = "$shortMonth-$desig-$branch-$grossEarn,$grossDed,$netAmt,$status"
                            recordsByEmp.getOrPut(empId) { mutableListOf() }.add(formatted)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }

        val historyMap = mutableMapOf<String, String>()
        for ((empId, list) in recordsByEmp) {
            val lastThree = list.take(3)
            historyMap[empId] = lastThree.joinToString(", ")
        }
        return historyMap
    }

    fun verify(
        conn: Connection,
        inputs: List<AttendanceVerifyInput>,
        year: Int = 2026,
        month: Int = 12,
        holidayDates: Set<LocalDate> = setOf(LocalDate.of(2026, 12, 25))
    ): AttendanceVerifyResponse {
        val results = mutableListOf<AttendanceVerifySingleResult>()
        val codes = inputs.map { it.code.trim().uppercase() }.filter { it.isNotBlank() }.distinct()
        val historyMap = fetchLastThreeSalaryHistory(conn, codes)

        for (input in inputs) {
            val cleanCode = input.code.trim()
            if (cleanCode.isBlank()) {
                results.add(
                    AttendanceVerifySingleResult(
                        code = input.code,
                        salary = "",
                        mismatches = listOf("Code is blank"),
                        salaryHistory = "",
                        saltier = ""
                    )
                )
                continue
            }

            var dto: MasterDataDto? = null
            try {
                val sql = "SELECT * FROM MasterData WHERE UPPER(TRIM(Code_2)) = UPPER(TRIM(?)) OR UPPER(TRIM(id)) = UPPER(TRIM(?)) LIMIT 1"
                conn.prepareStatement(sql).use { ps ->
                    ps.setString(1, cleanCode)
                    ps.setString(2, cleanCode)
                    ps.executeQuery().use { rs ->
                        if (rs.next()) {
                            dto = StaffRepository.parseMasterDataDto(rs)
                        }
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }

            if (dto == null) {
                results.add(
                    AttendanceVerifySingleResult(
                        code = cleanCode,
                        salary = "",
                        mismatches = listOf("Code not found in MasterData"),
                        salaryHistory = historyMap[cleanCode.uppercase()].orEmpty(),
                        saltier = ""
                    )
                )
                continue
            }

            val d = dto
            val mismatches = mutableListOf<String>()

            if (input.name.isNotBlank() && !input.name.trim().equals(d.employeeName.trim(), ignoreCase = true)) {
                mismatches.add("Name mismatch: input '${input.name}' vs db '${d.employeeName}'")
            }
            if (input.designation.isNotBlank() && !input.designation.trim().equals(d.designation.trim(), ignoreCase = true)) {
                mismatches.add("Designation mismatch: input '${input.designation}' vs db '${d.designation}'")
            }
            if (input.department.isNotBlank() && !input.department.trim().equals(d.department.trim(), ignoreCase = true)) {
                mismatches.add("Department mismatch: input '${input.department}' vs db '${d.department}'")
            }
            if (input.branch.isNotBlank() && !input.branch.trim().equals(d.branchName.trim(), ignoreCase = true)) {
                mismatches.add("Branch mismatch: input '${input.branch}' vs db '${d.branchName}'")
            }
            if (input.lender.isNotBlank() && !input.lender.trim().equals(d.lender.trim(), ignoreCase = true)) {
                mismatches.add("Lender mismatch: input '${input.lender}' vs db '${d.lender}'")
            }
            if (!datesMatch(input.doj, d.dojInAdhikar)) {
                mismatches.add("DOJ mismatch: input '${input.doj.trim()}' vs db '${d.dojInAdhikar}'")
            }

            val salary = d.salaryCode.ifBlank { d.slary }
            val salaryHistory = historyMap[cleanCode.uppercase()].orEmpty()
            val saltier = fetchSaltier(conn, d.designation, d.department)

            // Calculate exact working days, Sundays, and holidays from DB DOJ (falls back to input DOJ)
            val attDays = calculateAttendanceFromDoj(
                year = year,
                month = month,
                rawDoj = d.dojInAdhikar.ifBlank { input.doj },
                holidayDates = holidayDates
            )

            results.add(
                AttendanceVerifySingleResult(
                    code = cleanCode,
                    salary = salary,
                    mismatches = mismatches,
                    salaryHistory = salaryHistory,
                    saltier = saltier,
                    presentDays = attDays.presentDays,
                    weeklyOff = attDays.weeklyOff,
                    holidays = attDays.holidays,
                    totalPaidDays = attDays.totalPaidDays
                )
            )
        }

        return AttendanceVerifyResponse(results = results)
    }
}