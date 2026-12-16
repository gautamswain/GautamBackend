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

        // Strict Branch lookup: returns canonical DB branchname if matched, otherwise returns raw trimmed input
        // so Stage 1 triggers [Branch: ...] rectification instead of silently passing an invalid branch.
        fun resolveBranchStrict(rawBranch: String): String {
            val clean = rawBranch.trim()
            if (clean.isBlank()) return ""
            val key = clean.lowercase().replace(Regex("[^a-z0-9]"), "")
            return branchLookup[key]
                ?: officialBranches.find { it.equals(clean, ignoreCase = true) }
                ?: clean
        }

        // Strict Designation lookup: matches Designation table or shtcode aliases; returns raw input if unmatched
        // so Stage 1 triggers [Designation: ...] rectification.
        fun resolveDesignationStrict(rawDesignation: String): String {
            val clean = rawDesignation.trim()
            if (clean.isBlank()) return ""
            val normalized = clean.lowercase().replace(".", "").replace(Regex("\\s+"), " ").trim()
            val alphanumericKey = normalized.replace(Regex("[^a-z0-9]"), "")

            return shtcodeMap[normalized]
                ?: shtcodeMap[alphanumericKey]
                ?: fullDesignationMap[clean.lowercase()]
                ?: fullDesignationMap[alphanumericKey]
                ?: officialDesignations.find { it.designation.equals(clean, ignoreCase = true) }?.designation
                ?: clean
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