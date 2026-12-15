package com.example

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class SalaryHistoryUpsertItem(
    val id: Int,
    val slno: Int = 0,
    val month: String = "",
    @SerialName("sl_no_1") val slNo1: String = "",
    @SerialName("emp_id_2") val empId2: String = "",
    @SerialName("employee_name_3") val employeeName3: String = "",
    @SerialName("designation_7") val designation7: String = "",
    @SerialName("department_8") val department8: String = "",
    @SerialName("branch_name_9") val branchName9: String = "",
    @SerialName("portfolio_7") val portfolio7: String = "",
    @SerialName("paid_days_8") val paidDays8: Double = 0.0,
    @SerialName("basic_da_9") val basicDa9: Double = 0.0,
    @SerialName("hra_10") val hra10: Double = 0.0,
    @SerialName("conveyance_11") val conveyance11: Double = 0.0,
    @SerialName("medical_allowance_12") val medicalAllowance12: Double = 0.0,
    @SerialName("education_allowance_13") val educationAllowance13: Double = 0.0,
    @SerialName("lunch_canteen_allownance_14") val lunchCanteenAllowance14: Double = 0.0,
    @SerialName("special_allowance_15") val specialAllowance15: Double = 0.0,
    @SerialName("hravariable_39") val hravariable39: Double = 0.0,
    @SerialName("other_allowance_17") val otherAllowance17: Double = 0.0,
    @SerialName("daaosa_40") val daaosa40: Double = 0.0,
    @SerialName("arrears_increment_41") val arrearsIncrement41: Double = 0.0,
    @SerialName("epf55_49") val epf5549: Double = 0.0,
    @SerialName("esi56_50") val esi5650: Double = 0.0,
    @SerialName("professional_tax_22") val professionalTax22: Double = 0.0,
    @SerialName("tds_42") val tds42: Double = 0.0,
    @SerialName("staff_loan_43") val staffLoan43: Double = 0.0,
    @SerialName("staff_advance_44") val staffAdvance44: Double = 0.0,
    @SerialName("others_45") val others45: Double = 0.0,
    @SerialName("other_earnings_46") val otherEarnings46: Double = 0.0,
    @SerialName("gross_earnings_28") val grossEarnings28: Double = 0.0,
    @SerialName("gross_deductions_29") val grossDeductions29: Double = 0.0,
    @SerialName("net_amount_30") val netAmount30: Double = 0.0,
    @SerialName("status_00") val status00: String = "",
    @SerialName("bank_account_number_20") val bankAccountNumber20: String = "",
    @SerialName("ifsc_code_bank_branch_name_21") val ifscCodeBankBranchName21: String = "",
    @SerialName("bank_name_19") val bankName19: String = "",
    val backsalarygive: String = "",
)

@Serializable
data class SalaryHistoryUpsertRequest(
    val month: String = "",
    val sourceSheet: String = "",
    val records: List<SalaryHistoryUpsertItem> = emptyList()
)

@Serializable
data class MasterDataHistoryUpdateItem(
    val code: String,
    val a64: String = "",
    val salaryhistory63: String = ""
)

@Serializable
data class MasterDataHistoryBatchRequest(
    val updates: List<MasterDataHistoryUpdateItem> = emptyList()
)

@Serializable
data class SalaryHistoryIdRecord(
    val id: String = "",
    val emp_id_2: String = "",
    val month: String = ""
)

@Serializable
data class TursoBatchResultResponse(
    val status: String,
    val count: Int,
    val month: String = ""
)