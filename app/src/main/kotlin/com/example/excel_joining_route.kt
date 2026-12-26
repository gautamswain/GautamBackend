package com.example

import io.ktor.http.*
import io.ktor.http.content.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import org.apache.poi.ss.usermodel.DataFormatter
import org.apache.poi.ss.usermodel.WorkbookFactory

fun Route.newJoiningRouting() {
    post("/api/turso/newjoining") {
        val multipart = call.receiveMultipart()
        val employeeList = mutableListOf<NewJMasterDto>()
        val formatter = DataFormatter()

        // Load official branches & designations once for MasterDataValidator
        val officialBranches = MasterDataRepository.getOfficialBranches()
        val officialDesignations = MasterDataRepository.getOfficialDesignations()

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
                                        val rawDob = getCellString(row, 3)
                                        val rawDesig = getCellString(row, 4)
                                        val rawBranch = getCellString(row, 5)
                                        val rawDojAdhikar = getCellString(row, 7)
                                        val rawDojBranch = getCellString(row, 8)
                                        val rawAadhar = getCellString(row, 13)
                                        val rawPan = getCellString(row, 14)
                                        val rawAccount = getCellString(row, 16)
                                        val rawIfsc = getCellString(row, 17)

                                        val cleanAadhar = MasterDataValidator.validateAadhaar(rawAadhar).cleanedValue
                                        val cleanPan = MasterDataValidator.validatePan(rawPan).cleanedValue
                                        val cleanAccount = MasterDataValidator.validateBankAccount(rawAccount).cleanedValue
                                        val cleanIfsc = MasterDataValidator.validateIfsc(rawIfsc).cleanedValue
                                        val resolvedDesig = MasterDataValidator.resolveDesignationStrict(rawDesig, officialDesignations).cleanedValue
                                        val resolvedBranch = MasterDataValidator.resolveBranchStrict(rawBranch, officialBranches).cleanedValue

                                        val dto = NewJMasterDto(
                                            slNo = slNo,
                                            empName = MasterDataValidator.toProperCase(rawEmpName),
                                            fathersName = MasterDataValidator.toProperCase(getCellString(row, 2)),
                                            dob = MasterDataValidator.normalizeDate(rawDob).cleanedValue,
                                            designation = resolvedDesig,
                                            branchName = resolvedBranch,
                                            areaName = MasterDataValidator.toProperCase(getCellString(row, 6)),
                                            dojInAdhikar = MasterDataValidator.normalizeDate(rawDojAdhikar).cleanedValue,
                                            dojInBranch = MasterDataValidator.normalizeDate(rawDojBranch).cleanedValue,
                                            presentAddress = MasterDataValidator.cleanAddress(getCellString(row, 9)),
                                            permanentAddress = MasterDataValidator.cleanAddress(getCellString(row, 10)),
                                            education = getCellString(row, 11).uppercase(),
                                            contactNo = getCellString(row, 12),
                                            aadharNo = cleanAadhar,
                                            panNo = cleanPan,
                                            bankName = getCellString(row, 15).uppercase(),
                                            accountNo = cleanAccount,
                                            ifscCode = cleanIfsc,
                                            esi = getCellString(row, 18),
                                            uanNo = getCellString(row, 19),
                                            gender = MasterDataValidator.toProperCase(getCellString(row, 20)),
                                            contactno2 = getCellString(row, 21),
                                            email = getCellString(row, 22).lowercase(),
                                            companyExperience = getCellString(row, 23),
                                            refferencedBy = MasterDataValidator.toProperCase(getCellString(row, 24)),
                                            interviewdBy = MasterDataValidator.toProperCase(getCellString(row, 25))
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