package com.example

import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*

fun Application.configureRouting() {
    routing {
        bulkLetterRoutes {
            TursoDatabaseService.getConnection() ?: throw IllegalStateException("Database connection failed")
        }

        get("/api/turso/salary-history/max-id") {
            val maxId = TursoDatabaseService.getMaxSalaryHistoryId()
            call.respond(mapOf("maxId" to maxId, "nextId" to (maxId + 1)))
        }

        get("/api/turso/salary-history") {
            val month = call.request.queryParameters["month"] ?: ""
            val rows = TursoDatabaseService.getSalaryHistoryIdsByMonth(month)
            call.respond(mapOf("records" to rows))
        }

        post("/api/turso/upsert-salary-history") {
            val req = call.receive<SalaryHistoryUpsertRequest>()
            val count = TursoDatabaseService.upsertSalaryHistoryBatch(req.records)
            call.respond(TursoBatchResultResponse(status = "success", count = count, month = req.month))
        }

        post("/api/turso/update-masterdata-salaryhistory") {
            val req = call.receive<MasterDataHistoryBatchRequest>()
            val count = TursoDatabaseService.updateMasterDataSalaryHistoryBatch(req.updates)
            call.respond(TursoBatchResultResponse(status = "success", count = count))
        }
    }
}