package com.example

import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.http.content.*
import io.ktor.http.*
import org.apache.poi.ss.usermodel.DataFormatter
import org.apache.poi.ss.usermodel.WorkbookFactory
import java.io.InputStream
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.format.DateTimeParseException
import java.time.temporal.ChronoField
import java.util.Locale

fun Route.newJoiningRouting() {
    post("/api/turso/newjoining") {
        val multipart = call.receiveMultipart()
        val employeeList = mutableListOf<NewJMasterDto>()
        val formatter = DataFormatter()

        // Load official branches dynamically and build normalized lookup map
        val officialBranches = MasterDataRepository.getOfficialBranches()
        val branchLookup = officialBranches.associateBy { it.lowercase().replace(Regex("[^a-z0-9]"), "") }

        // Load official designations dynamically and build normalized lookup maps (shtcodeMap & fullDesignationMap)
        val officialDesignations = MasterDataRepository.getOfficialDesignations()
        val shtcodeMap = mutableMapOf<String, String>()
        val fullDesignationMap = mutableMapOf<String, String>()

        for (ent in officialDesignations) {
            if (ent.designation.isNotBlank()) {
                fullDesignationMap[ent.designation.lowercase()] = ent.designation
                fullDesignationMap[ent.designation.lowercase().replace(Regex("[^a-z0-9]"), "")] = ent.designation

                if (ent.shtcode.isNotBlank()) {
                    val aliases = ent.shtcode.split(Regex("[,/|;]+"))
                    for (alias in aliases) {
                        val cleanAlias = alias.trim().lowercase().replace(".", "")
                        if (cleanAlias.isNotBlank()) {
                            shtcodeMap[cleanAlias] = ent.designation
                            shtcodeMap[cleanAlias.replace(Regex("[^a-z0-9]"), "")] = ent.designation
                        }
                    }
                }
            }
        }

        // Strict Branch lookup:
        // 1) Direct / normalized text match against BranchDetails
        // 2) Numeric token in 200..299 (e.g., 209, [209], {209}) -> 1-based row number (9th record)
        fun resolveBranchStrict(rawBranch: String): String {
            val clean = rawBranch.trim()
            if (clean.isBlank()) return ""

            val nameOnly = clean
                .replace(Regex("\\s*[-–—/]?\\s*\\(?\\d+\\)?\\s*$"), "")
                .trim()
            val fullKey = clean.lowercase().replace(Regex("[^a-z0-9]"), "")
            val nameKey = nameOnly.lowercase().replace(Regex("[^a-z0-9]"), "")

            branchLookup[fullKey]?.let { return it }
            branchLookup[nameKey]?.let { return it }
            officialBranches.find { it.equals(clean, ignoreCase = true) }?.let { return it }
            officialBranches.find { it.equals(nameOnly, ignoreCase = true) }?.let { return it }

            val branchRowNum = extractRowNumberInRange(clean, 200, 299)
            if (branchRowNum != null && branchRowNum in 1..officialBranches.size) {
                return officialBranches[branchRowNum - 1]
            }

            return clean
        }

       // Strict Designation lookup:
        // 1) Direct text / shtcode match against designation table
        // 2) Numeric token in 100..199 (e.g., 108, [108], {108}) -> 1-based row number (8th record)
        fun resolveDesignationStrict(rawDesignation: String): String {
            val clean = rawDesignation.trim()
            if (clean.isBlank()) return ""

            val desigOnly = clean
                .replace(Regex("\\s*[-–—/]?\\s*\\(?\\d+\\)?\\s*$"), "")
                .trim()
            val normalized = desigOnly.lowercase().replace(".", "").replace(Regex("\\s+"), " ").trim()
            val alphanumericKey = normalized.replace(Regex("[^a-z0-9]"), "")

            shtcodeMap[normalized]?.let { return it }
            shtcodeMap[alphanumericKey]?.let { return it }
            fullDesignationMap[desigOnly.lowercase()]?.let { return it }
            fullDesignationMap[alphanumericKey]?.let { return it }
            officialDesignations.find { it.designation.equals(clean, ignoreCase = true) }?.designation?.let { return it }
            officialDesignations.find { it.designation.equals(desigOnly, ignoreCase = true) }?.designation?.let { return it }

            val desigRowNum = extractRowNumberInRange(clean, 100, 199)
            if (desigRowNum != null && desigRowNum in 1..officialDesignations.size) {
                return officialDesignations[desigRowNum - 1].designation
            }

            return clean
        }

        fun cleanAndFormatDate(rawDate: String): String {
            val cleanStr = rawDate.trim()
            if (cleanStr.isBlank()) return ""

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
                    return parsedDate.format(DateTimeFormatter.ISO_LOCAL_DATE)
                } catch (_: DateTimeParseException) {}
            }
            return rawDate.trim()
        }

        fun toProperCase(text: String): String {
            if (text.isBlank()) return ""
            return text.trim().lowercase().split(Regex("\\s+"))
                .joinToString(" ") { word ->
                    word.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.ENGLISH) else it.toString() }
                }
        }

        fun cleanAddress(rawAddress: String): String {
            if (rawAddress.isBlank()) return ""
            val normalized = rawAddress.replace("\r\n", ", ")
                .replace("\n", ", ")
                .replace("\r", ", ")
                .replace(Regex("\\s+"), " ")
                .trim()

            return normalized.split(", ").map { part ->
                part.split("/").map { subPart ->
                    subPart.split(" ").map { word ->
                        if (word.isNotEmpty()) {
                            word.lowercase().replaceFirstChar { it.titlecase(Locale.ENGLISH) }
                        } else ""
                    }.joinToString(" ")
                }.joinToString("/")
            }.joinToString(", ")
        }

        multipart.forEachPart { part ->
            when (part) {
                is PartData.FileItem -> {
                    val fileBytes = part.streamProvider().readBytes()
                    if (fileBytes.isNotEmpty()) {
                        fileBytes.inputStream().use { inputStream ->
                            WorkbookFactory.create(inputStream).use { workbook ->
                                val sheet = workbook.getSheetAt(0)

                                fun getCellString(row: org.apache.poi.ss.usermodel.Row, index: Int): String {
                                    val cell = row.getCell(index) ?: return ""
                                    return when (cell.cellType) {
                                        org.apache.poi.ss.usermodel.CellType.NUMERIC -> {
                                            val fmtStr = cell.cellStyle?.dataFormatString ?: ""
                                            if (org.apache.poi.ss.usermodel.DateUtil.isCellDateFormatted(cell) || fmtStr.startsWith("00")) {
                                                formatter.formatCellValue(cell).trim()
                                            } else {
                                                java.math.BigDecimal.valueOf(cell.numericCellValue)
                                                    .stripTrailingZeros()
                                                    .toPlainString()
                                                    .trim()
                                            }
                                        }
                                        else -> formatter.formatCellValue(cell).trim()
                                    }
                                }

                                // Auto-detect 0-based header row ("Sl.No") so blank/title rows above it don't break parsing
                                var headerRowIndex = 0
                                for (r in 0..minOf(5, sheet.lastRowNum)) {
                                    val candidateRow = sheet.getRow(r) ?: continue
                                    val c0 = getCellString(candidateRow, 0).lowercase().replace(".", "").trim()
                                    val c1 = getCellString(candidateRow, 1).lowercase().trim()
                                    if (c0 == "slno" || c1.contains("emp name") || c1.contains("employee name")) {
                                        headerRowIndex = r
                                        break
                                    }
                                }

                                // Iterate by explicit 0-based row index (never sheet.drop, which skips null rows)
                                val startRow = headerRowIndex + 1
                                val endRow = minOf(sheet.lastRowNum, headerRowIndex + 25)
                                for (r in startRow..endRow) {
                                    val row = sheet.getRow(r) ?: continue
                                    val slNo = getCellString(row, 0)
                                    val rawEmpName = getCellString(row, 1)

                                    if (slNo.isNotBlank() && rawEmpName.isNotBlank() && slNo.lowercase() != "sl.no") {
                                        val rawAadhar = getCellString(row, 13)
                                        val rawAccount = getCellString(row, 16)
                                        val rawDob = getCellString(row, 3)
                                        val rawDojAdhikar = getCellString(row, 7)
                                        val rawDojBranch = getCellString(row, 8)

                                        val cleanAadhar = rawAadhar.replace(Regex("[^0-9]"), "").trim()
                                        val cleanAccount = rawAccount.replace(Regex("[^0-9]"), "").trim()

                                        val dto = NewJMasterDto(
                                            slNo = slNo,
                                            empName = toProperCase(rawEmpName),
                                            fathersName = toProperCase(getCellString(row, 2)),
                                            dob = cleanAndFormatDate(rawDob),
                                            designation = resolveDesignationStrict(getCellString(row, 4)),
                                            branchName = resolveBranchStrict(getCellString(row, 5)),
                                            areaName = toProperCase(getCellString(row, 6)),
                                            dojInAdhikar = cleanAndFormatDate(rawDojAdhikar),
                                            dojInBranch = cleanAndFormatDate(rawDojBranch),
                                            presentAddress = cleanAddress(getCellString(row, 9)),
                                            permanentAddress = cleanAddress(getCellString(row, 10)),
                                            education = getCellString(row, 11).uppercase(),
                                            contactNo = getCellString(row, 12),
                                            aadharNo = cleanAadhar,
                                            panNo = getCellString(row, 14).replace(Regex("[^A-Za-z0-9]"), "").trim().uppercase(),
                                            bankName = getCellString(row, 15).uppercase(),
                                            accountNo = cleanAccount,
                                            ifscCode = getCellString(row, 17).replace(Regex("[^A-Za-z0-9]"), "").trim().uppercase(),
                                            esi = getCellString(row, 18),
                                            uanNo = getCellString(row, 19),
                                            gender = toProperCase(getCellString(row, 20)),
                                            contactno2 = getCellString(row, 21),
                                            email = getCellString(row, 22).lowercase(),
                                            companyExperience = getCellString(row, 23),
                                            refferencedBy = toProperCase(getCellString(row, 24)),
                                            interviewdBy = toProperCase(getCellString(row, 25))
                                        )
                                        employeeList.add(dto)
                                    }
                                }
                            }
                        }
                    }
                }
                else -> {}
            }
            part.dispose()
        }

        call.respond(HttpStatusCode.OK, employeeList)
    }
}

// Extract a 1-based row number ONLY from tokens in the allowed range:
        // - Designation: 100..199 -> returns (code - 100), e.g., 108 -> 8
        // - Branch:      200..299 -> returns (code - 200), e.g., 209 -> 9
        // Supported delimiters: spaces, comma (,), hyphen (-), [], {}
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