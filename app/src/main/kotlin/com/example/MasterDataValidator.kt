package com.example

import java.sql.Connection
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.format.DateTimeParseException
import java.time.temporal.ChronoField
import java.util.Locale

data class ValidationResult(
    val isValid: Boolean,
    val cleanedValue: String,
    val errorMessage: String? = null
)

data class RowValidationResult(
    val validUpdates: Map<String, String>,
    val errors: List<String>
) {
    val isValid: Boolean get() = errors.isEmpty()
}

object MasterDataValidator {

    // =========================================================================
    // 1. VERHOEFF ALGORITHM TABLES (Official Aadhaar Checksum Validation)
    // =========================================================================
    private val verhoeffD = arrayOf(
        intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9),
        intArrayOf(1, 2, 3, 4, 0, 6, 7, 8, 9, 5),
        intArrayOf(2, 3, 4, 0, 1, 7, 8, 9, 5, 6),
        intArrayOf(3, 4, 0, 1, 2, 8, 9, 5, 6, 7),
        intArrayOf(4, 0, 1, 2, 3, 9, 5, 6, 7, 8),
        intArrayOf(5, 9, 8, 7, 6, 0, 4, 3, 2, 1),
        intArrayOf(6, 5, 9, 8, 7, 1, 0, 4, 3, 2),
        intArrayOf(7, 6, 5, 9, 8, 2, 1, 0, 4, 3),
        intArrayOf(8, 7, 6, 5, 9, 3, 2, 1, 0, 4),
        intArrayOf(9, 8, 7, 6, 5, 4, 3, 2, 1, 0)
    )

    private val verhoeffP = arrayOf(
        intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9),
        intArrayOf(1, 5, 7, 6, 2, 8, 3, 0, 9, 4),
        intArrayOf(5, 8, 0, 3, 7, 9, 6, 1, 4, 2),
        intArrayOf(8, 9, 1, 6, 0, 4, 3, 5, 2, 7),
        intArrayOf(9, 4, 5, 3, 1, 2, 6, 8, 7, 0),
        intArrayOf(4, 2, 8, 6, 5, 7, 3, 9, 0, 1),
        intArrayOf(2, 7, 9, 3, 8, 0, 6, 4, 1, 5),
        intArrayOf(7, 0, 4, 6, 9, 1, 3, 2, 5, 8)
    )

    private fun isValidVerhoeff(num: String): Boolean {
        var c = 0
        val reversed = num.reversed()
        for (i in reversed.indices) {
            val digit = reversed[i].digitToIntOrNull() ?: return false
            c = verhoeffD[c][verhoeffP[i % 8][digit]]
        }
        return c == 0
    }

    // =========================================================================
    // 2. FORMAT & SYNTAX VALIDATION + CLEANING
    // =========================================================================

    fun toProperCase(text: String): String {
        if (text.isBlank()) return ""
        return text.trim().lowercase().split(Regex("\\s+"))
            .joinToString(" ") { word ->
                word.replaceFirstChar {
                    if (it.isLowerCase()) it.titlecase(Locale.ENGLISH) else it.toString()
                }
            }
    }

    fun cleanAddress(rawAddress: String): String {
        if (rawAddress.isBlank()) return ""
        val normalized = rawAddress.replace("\r\n", ", ")
            .replace("\n", ", ")
            .replace("\r", ", ")
            .replace(Regex("\\s+"), " ")
            .trim()

        return normalized.split(", ").joinToString(", ") { part ->
            part.split("/").joinToString("/") { subPart ->
                subPart.split(" ").joinToString(" ") { word ->
                    if (word.isNotEmpty()) {
                        word.lowercase().replaceFirstChar { it.titlecase(Locale.ENGLISH) }
                    } else ""
                }
            }
        }
    }

    fun validateAadhaar(raw: String): ValidationResult {
        val clean = raw.replace(Regex("[^0-9]"), "").trim()
        if (clean.length != 12) {
            return ValidationResult(false, clean, "Invalid Aadhaar '$raw': must be exactly 12 digits")
        }
        if (clean[0] !in '2'..'9') {
            return ValidationResult(false, clean, "Invalid Aadhaar '$clean': cannot start with 0 or 1")
        }
        if (!isValidVerhoeff(clean)) {
            return ValidationResult(false, clean, "Invalid Aadhaar '$clean': failed Verhoeff checksum")
        }
        return ValidationResult(true, clean)
    }

    fun validatePan(raw: String): ValidationResult {
        val clean = raw.replace(Regex("[^A-Za-z0-9]"), "").trim().uppercase()
        val panRegex = Regex("^[A-Z]{5}[0-9]{4}[A-Z]$")
        if (!panRegex.matches(clean)) {
            return ValidationResult(false, clean, "Invalid PAN '$raw': must match format ABCDE1234F")
        }
        return ValidationResult(true, clean)
    }

    fun validateIfsc(raw: String): ValidationResult {
        val clean = raw.replace(Regex("[^A-Za-z0-9]"), "").trim().uppercase()
        val ifscRegex = Regex("^[A-Z]{4}0[A-Z0-9]{6}$")
        if (!ifscRegex.matches(clean)) {
            return ValidationResult(false, clean, "Invalid IFSC '$raw': must be 11 chars (e.g., SBIN0001234)")
        }
        return ValidationResult(true, clean)
    }

    fun validateBankAccount(raw: String): ValidationResult {
        val clean = raw.replace(Regex("[^0-9]"), "").trim()
        if (clean.length !in 8..20) {
            return ValidationResult(false, clean, "Invalid Bank Account '$raw': must be 8 to 20 digits")
        }
        return ValidationResult(true, clean)
    }

    fun validateMobile(raw: String): ValidationResult {
        var clean = raw.replace(Regex("[^0-9]"), "").trim()
        if (clean.length == 12 && clean.startsWith("91")) {
            clean = clean.substring(2)
        } else if (clean.length == 11 && clean.startsWith("0")) {
            clean = clean.substring(1)
        }
        if (clean.length != 10 || clean[0] !in '6'..'9') {
            return ValidationResult(false, clean, "Invalid Mobile '$raw': must be a valid 10-digit Indian number")
        }
        return ValidationResult(true, clean)
    }

    fun validateEmail(raw: String): ValidationResult {
        val clean = raw.trim().lowercase()
        val emailRegex = Regex("^[a-z0-9._%+\\-]+@[a-z0-9.\\-]+\\.[a-z]{2,}$")
        if (!emailRegex.matches(clean)) {
            return ValidationResult(false, clean, "Invalid Email '$raw'")
        }
        return ValidationResult(true, clean)
    }

    fun validateSalary(raw: String): ValidationResult {
        val clean = raw.trim()
            .replace("Rs.", "", ignoreCase = true)
            .replace("rs", "", ignoreCase = true)
            .replace("/-", "")
            .replace(",", "")
            .replace(" ", "")
        val num = clean.toDoubleOrNull()
        if (num == null || num < 0.0) {
            return ValidationResult(false, clean, "Invalid Salary '$raw': must be a positive number")
        }
        val formatted = if (num % 1.0 == 0.0) num.toLong().toString() else num.toString()
        return ValidationResult(true, formatted)
    }

    fun normalizeDate(rawDate: String): ValidationResult {
        val cleanStr = rawDate.trim()
        if (cleanStr.isBlank()) return ValidationResult(true, "")

        val customFormatterD = DateTimeFormatterBuilder()
            .appendPattern("d-MMM-")
            .appendValueReduced(ChronoField.YEAR, 2, 2, 1950)
            .toFormatter(Locale.ENGLISH)

        val customFormatterDd = DateTimeFormatterBuilder()
            .appendPattern("dd-MMM-")
            .appendValueReduced(ChronoField.YEAR, 2, 2, 1950)
            .toFormatter(Locale.ENGLISH)

        val formatters = listOf(
            customFormatterD,
            customFormatterDd,
            DateTimeFormatter.ofPattern("d-MMM-yyyy", Locale.ENGLISH),
            DateTimeFormatter.ofPattern("dd-MMM-yyyy", Locale.ENGLISH),
            DateTimeFormatter.ofPattern("d/MMM/yy", Locale.ENGLISH),
            DateTimeFormatter.ofPattern("dd/MMM/yy", Locale.ENGLISH),
            DateTimeFormatter.ofPattern("d/MMM/yyyy", Locale.ENGLISH),
            DateTimeFormatter.ofPattern("dd/MMM/yyyy", Locale.ENGLISH),
            DateTimeFormatter.ISO_LOCAL_DATE,
            DateTimeFormatter.ofPattern("d-M-yyyy"),
            DateTimeFormatter.ofPattern("dd-MM-yyyy"),
            DateTimeFormatter.ofPattern("d/M/yyyy"),
            DateTimeFormatter.ofPattern("dd/MM/yyyy"),
            DateTimeFormatter.ofPattern("d.M.yyyy"),
            DateTimeFormatter.ofPattern("dd.MM.yyyy")
        )

        for (fmt in formatters) {
            try {
                val parsedDate = LocalDate.parse(cleanStr, fmt)
                return ValidationResult(true, parsedDate.format(DateTimeFormatter.ISO_LOCAL_DATE))
            } catch (_: DateTimeParseException) { }
        }
        return ValidationResult(false, cleanStr, "Invalid Date format '$rawDate'")
    }

    // =========================================================================
    // 3. STRICT DB LOOKUPS (Branch 200..299 & Designation 100..199 / shtcode)
    // =========================================================================

    fun extractRowNumberInRange(rawText: String, minCode: Int, maxCode: Int): Int? {
        val clean = rawText.trim()
        if (clean.isBlank()) return null
        val tokens = clean
            .split(Regex("[\\s,\\-\\[\\]\\{\\}]+"))
            .map { it.trim() }
            .filter { it.matches(Regex("^\\d{3}$")) }

        for (tok in tokens) {
            val code = tok.toIntOrNull() ?: continue
            if (code in minCode..maxCode) {
                val rowNum = code - minCode
                if (rowNum > 0) return rowNum
            }
        }
        return null
    }

    fun resolveBranchStrict(rawBranch: String, officialBranches: List<String>): ValidationResult {
        val clean = rawBranch.trim()
        if (clean.isBlank()) return ValidationResult(false, "", "Branch cannot be blank")

        val branchLookup = officialBranches.associateBy { it.lowercase().replace(Regex("[^a-z0-9]"), "") }
        val nameOnly = clean.replace(Regex("\\s*[-–—/]?\\s*\\(?\\d+\\)?\\s*$"), "").trim()
        val fullKey = clean.lowercase().replace(Regex("[^a-z0-9]"), "")
        val nameKey = nameOnly.lowercase().replace(Regex("[^a-z0-9]"), "")

        branchLookup[fullKey]?.let { return ValidationResult(true, it) }
        branchLookup[nameKey]?.let { return ValidationResult(true, it) }
        officialBranches.find { it.equals(clean, ignoreCase = true) }?.let { return ValidationResult(true, it) }
        officialBranches.find { it.equals(nameOnly, ignoreCase = true) }?.let { return ValidationResult(true, it) }

        val branchRowNum = extractRowNumberInRange(clean, 200, 299)
        if (branchRowNum != null && branchRowNum in 1..officialBranches.size) {
            return ValidationResult(true, officialBranches[branchRowNum - 1])
        }

        return ValidationResult(false, clean, "Invalid Branch '$rawBranch': not found in BranchDetails")
    }

    fun resolveDesignationStrict(
        rawDesignation: String,
        officialDesignations: List<DesignationEntity>
    ): ValidationResult {
        val clean = rawDesignation.trim()
        if (clean.isBlank()) return ValidationResult(false, "", "Designation cannot be blank")

        val shtcodeMap = mutableMapOf<String, String>()
        val fullDesignationMap = mutableMapOf<String, String>()

        for (ent in officialDesignations) {
            if (ent.designation.isNotBlank()) {
                fullDesignationMap[ent.designation.lowercase()] = ent.designation
                fullDesignationMap[ent.designation.lowercase().replace(Regex("[^a-z0-9]"), "")] = ent.designation
                if (ent.shtcode.isNotBlank()) {
                    ent.shtcode.split(Regex("[,/|;]+")).forEach { alias ->
                        val cleanAlias = alias.trim().lowercase().replace(".", "")
                        if (cleanAlias.isNotBlank()) {
                            shtcodeMap[cleanAlias] = ent.designation
                            shtcodeMap[cleanAlias.replace(Regex("[^a-z0-9]"), "")] = ent.designation
                        }
                    }
                }
            }
        }

        val desigOnly = clean.replace(Regex("\\s*[-–—/]?\\s*\\(?\\d+\\)?\\s*$"), "").trim()
        val normalized = desigOnly.lowercase().replace(".", "").replace(Regex("\\s+"), " ").trim()
        val alphanumericKey = normalized.replace(Regex("[^a-z0-9]"), "")

        shtcodeMap[normalized]?.let { return ValidationResult(true, it) }
        shtcodeMap[alphanumericKey]?.let { return ValidationResult(true, it) }
        fullDesignationMap[desigOnly.lowercase()]?.let { return ValidationResult(true, it) }
        fullDesignationMap[alphanumericKey]?.let { return ValidationResult(true, it) }
        officialDesignations.find { it.designation.equals(clean, ignoreCase = true) }?.designation?.let { return ValidationResult(true, it) }
        officialDesignations.find { it.designation.equals(desigOnly, ignoreCase = true) }?.designation?.let { return ValidationResult(true, it) }

        val desigRowNum = extractRowNumberInRange(clean, 100, 199)
        if (desigRowNum != null && desigRowNum in 1..officialDesignations.size) {
            return ValidationResult(true, officialDesignations[desigRowNum - 1].designation)
        }

        return ValidationResult(false, clean, "Invalid Designation '$rawDesignation': not found in designation table")
    }

    // =========================================================================
    // 4. DUPLICATE CHECKS (Database + In-Batch Excel)
    // =========================================================================

    private fun checkDuplicateInDb(
        conn: Connection,
        columnName: String,
        value: String,
        excludeEmpCode: String?
    ): String? {
        if (value.isBlank()) return null
        val sql = if (excludeEmpCode.isNullOrBlank()) {
            """SELECT Code_2 FROM MasterData WHERE UPPER(TRIM("$columnName")) = UPPER(TRIM(?)) LIMIT 1"""
        } else {
            """SELECT Code_2 FROM MasterData WHERE UPPER(TRIM("$columnName")) = UPPER(TRIM(?)) AND UPPER(TRIM(Code_2)) != UPPER(TRIM(?)) LIMIT 1"""
        }
        return try {
            conn.prepareStatement(sql).use { ps ->
                ps.setString(1, value)
                if (!excludeEmpCode.isNullOrBlank()) {
                    ps.setString(2, excludeEmpCode)
                }
                ps.executeQuery().use { rs ->
                    if (rs.next()) rs.getString("Code_2")?.trim() else null
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    fun checkBatchDuplicates(
        rows: List<Pair<String, Map<String, String>>>,
        uniqueColumns: Set<String> = setOf("aadhar_card_no_16", "pan_card_no_17", "bank_account_number_20")
    ): Map<String, List<String>> {
        val seen = mutableMapOf<String, MutableMap<String, String>>() // col -> (value -> firstCode)
        val errorsByCode = mutableMapOf<String, MutableList<String>>()

        for ((code, fields) in rows) {
            for ((col, rawVal) in fields) {
                val colLower = col.trim().lowercase()
                if (colLower !in uniqueColumns) continue
                val normVal = rawVal.replace(Regex("[^A-Za-z0-9]"), "").uppercase()
                if (normVal.isBlank()) continue

                val colMap = seen.getOrPut(colLower) { mutableMapOf() }
                val existingCode = colMap[normVal]
                if (existingCode != null && !existingCode.equals(code, ignoreCase = true)) {
                    errorsByCode.getOrPut(code) { mutableListOf() }
                        .add("Duplicate $col in Excel (same as $existingCode)")
                } else {
                    colMap[normVal] = code
                }
            }
        }
        return errorsByCode
    }

    // =========================================================================
    // 5. CENTRAL ENTRY POINT (Shared by New Joining & Job 15)
    // =========================================================================

    fun validateField(
        conn: Connection,
        columnName: String,
        rawValue: String,
        empCode: String? = null,
        officialBranches: List<String> = emptyList(),
        officialDesignations: List<DesignationEntity> = emptyList()
    ): ValidationResult {
        val col = columnName.trim().lowercase()
        val trimmed = rawValue.trim()
        if (trimmed.isBlank()) return ValidationResult(true, "")

        val res = when (col) {
    "employee_name_3", "fathers_name_4" ->
        ValidationResult(true, toProperCase(trimmed))

    "present_address_11", "permanent_address_12" ->
        ValidationResult(true, cleanAddress(trimmed))

    "aadhar_card_no_16" -> validateAadhaar(trimmed)
    "pan_card_no_17" -> validatePan(trimmed)
    "ifsc_code_bank_branch_name_21" -> validateIfsc(trimmed)
    "bank_account_number_20" -> validateBankAccount(trimmed)

    "personal_contact_number_14", "contact_no_2_15" ->
        validateMobile(trimmed)

    "email61_personal_52", "mail_id_office_58" ->
        validateEmail(trimmed)

    "salary_code_47", "slary_37" ->
        validateSalary(trimmed)

    "dob_6", "doj_in_adhikar_10", "dol_25", "date_of_resignation_32", "last_working_date_33", "exit_date_56" ->
        normalizeDate(trimmed)

    "branch_name_9" ->
        if (officialBranches.isNotEmpty()) resolveBranchStrict(trimmed, officialBranches)
        else ValidationResult(true, trimmed)

    "designation_7" ->
        if (officialDesignations.isNotEmpty()) resolveDesignationStrict(trimmed, officialDesignations)
        else ValidationResult(true, trimmed)

    else -> ValidationResult(true, trimmed)
}

        if (!res.isValid) return res

        // Duplicate checks in Turso MasterData for unique identity/bank fields
        val duplicateCheckCols = setOf("aadhar_card_no_16", "pan_card_no_17", "bank_account_number_20")
        if (col in duplicateCheckCols) {
            val dupCode = checkDuplicateInDb(conn, columnName, res.cleanedValue, empCode)
            if (dupCode != null) {
                return ValidationResult(
                    false,
                    res.cleanedValue,
                    "Duplicate $columnName '${res.cleanedValue}' already exists in $dupCode"
                )
            }
        }

        return res
    }

    fun validateRow(
        conn: Connection,
        empCode: String?,
        fields: Map<String, String>,
        officialBranches: List<String> = emptyList(),
        officialDesignations: List<DesignationEntity> = emptyList()
    ): RowValidationResult {
        val validUpdates = linkedMapOf<String, String>()
        val errors = mutableListOf<String>()

        for ((col, rawVal) in fields) {
            if (rawVal.isBlank()) continue
            val result = validateField(
                conn = conn,
                columnName = col,
                rawValue = rawVal,
                empCode = empCode,
                officialBranches = officialBranches,
                officialDesignations = officialDesignations
            )
            if (result.isValid) {
                validUpdates[col] = result.cleanedValue
            } else {
                errors.add(result.errorMessage ?: "Invalid value for $col")
            }
        }

        return RowValidationResult(validUpdates = validUpdates, errors = errors)
    }
}