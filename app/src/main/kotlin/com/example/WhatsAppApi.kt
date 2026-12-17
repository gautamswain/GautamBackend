package com.example

import io.ktor.client.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.delay
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@Serializable
data class WhatsAppApiRequest(
    val target: String,             // 10-digit phone (9876543210), 91..., ba Group ID (120363...@g.us)
    val message: String = "",       // Text message ba Image ra caption
    val imageUrl: String? = null    // Optional: Image URL dele /send-image call heba
)

@Serializable
data class WhatsAppApiResponse(
    val success: Boolean,
    val mode: String,               // "text" ba "image"
    val target: String,
    val message: String
)

private fun normalizeWhatsAppTarget(raw: String): String {
    val clean = raw.trim()
    if (clean.endsWith("@g.us") || clean.endsWith("@s.whatsapp.net")) return clean
    val digits = clean.filter { it.isDigit() }
    return when {
        digits.length == 10 -> "91$digits"
        digits.length == 12 && digits.startsWith("91") -> digits
        else -> ""
    }
}

fun Route.whatsAppApiRoutes(httpClient: HttpClient) {
    val baileysBaseUrl = "https://whatsapp-baileys-v0w4.onrender.com"
    val baileysApiKey = System.getenv("BAILEYS_API_KEY") ?: "adhikar_secret_123"

    post("/api/whatsapp/send") {
        val req = try {
            call.receive<WhatsAppApiRequest>()
        } catch (e: Exception) {
            call.respond(
                HttpStatusCode.BadRequest,
                WhatsAppApiResponse(false, "error", "", "Invalid JSON body: ${e.message}")
            )
            return@post
        }

        val target = normalizeWhatsAppTarget(req.target)
        val hasImage = !req.imageUrl.isNullOrBlank()
        val hasMessage = req.message.isNotBlank()

        if (target.isEmpty()) {
            call.respond(
                HttpStatusCode.BadRequest,
                WhatsAppApiResponse(false, "error", req.target, "Invalid phone number or Group ID")
            )
            return@post
        }
        if (!hasImage && !hasMessage) {
            call.respond(
                HttpStatusCode.BadRequest,
                WhatsAppApiResponse(false, "error", target, "Provide either 'message' or 'imageUrl'")
            )
            return@post
        }

        // 1. Render Baileys server sleep re thile wake up kariba
        try {
            val ping = httpClient.get("$baileysBaseUrl/")
            if (!ping.status.isSuccess()) delay(15_000)
        } catch (_: Exception) {
            delay(15_000)
        }

        // 2. Image thile /send-image, natuchele /send-message ku call kariba
        val endpoint = if (hasImage) "$baileysBaseUrl/send-image" else "$baileysBaseUrl/send-message"
        val jsonBody = if (hasImage) {
            buildJsonObject {
                put("phone", target)
                put("imageUrl", req.imageUrl!!.trim())
                put("caption", req.message.trim())
            }.toString()
        } else {
            buildJsonObject {
                put("phone", target)
                put("message", req.message.trim())
            }.toString()
        }

        try {
            val resp = httpClient.post(endpoint) {
                contentType(ContentType.Application.Json)
                header("x-api-key", baileysApiKey)
                setBody(jsonBody)
            }
            val respBody = resp.bodyAsText()

            if (resp.status.isSuccess()) {
                call.respond(
                    HttpStatusCode.OK,
                    WhatsAppApiResponse(true, if (hasImage) "image" else "text", target, respBody)
                )
            } else {
                call.respond(
                    HttpStatusCode.BadGateway,
                    WhatsAppApiResponse(false, if (hasImage) "image" else "text", target, "Baileys error (${resp.status.value}): $respBody")
                )
            }
        } catch (e: Exception) {
            call.respond(
                HttpStatusCode.InternalServerError,
                WhatsAppApiResponse(false, if (hasImage) "image" else "text", target, e.message ?: "Unknown error")
            )
        }
    }
}