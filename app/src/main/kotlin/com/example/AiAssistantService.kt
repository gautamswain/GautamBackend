package com.example

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import java.net.HttpURLConnection
import java.net.URI

@Serializable
data class AskRequest(
    val question: String
)

@Serializable
data class AskResponse(
    val answer: String,
    val toolExecuted: String? = null
)

object AiAssistantService {
    private val jsonParser = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    suspend fun processUserQuestion(question: String): AskResponse = withContext(Dispatchers.IO) {
        val apiKey = System.getenv("GEMINI_API_KEY")?.trim()?.trim('"')?.trim('\'').orEmpty()
        val mcpApiKey = System.getenv("MCP_API_KEY")?.trim()?.trim('"').orEmpty().ifBlank { "GautamKitor_Secure_MCP_2026" }
        val port = System.getenv("PORT")?.trim() ?: "8080"
        val mcpBaseUrl = "http://localhost:$port/mcp"

        if (apiKey.isBlank()) {
            return@withContext AskResponse(answer = "GEMINI_API_KEY is not configured on server.")
        }

        try {
            val geminiModel = "gemini-flash-latest"
            val geminiUrl = "https://generativelanguage.googleapis.com/v1beta/models/$geminiModel:generateContent?key=$apiKey"

            val toolsJson = buildJsonArray {
                addJsonObject {
                    putJsonArray("functionDeclarations") {
                        addJsonObject {
                            put("name", "get_database_schema")
                            put("description", "Returns all database table names and columns from sqlite_master.")
                            putJsonObject("parameters") {
                                put("type", "OBJECT")
                                putJsonObject("properties") {}
                            }
                        }
                        addJsonObject {
                            put("name", "run_select_query")
                            put("description", "Runs a read-only SELECT query against the Turso SQLite database.")
                            putJsonObject("parameters") {
                                put("type", "OBJECT")
                                putJsonObject("properties") {
                                    putJsonObject("sql") {
                                        put("type", "STRING")
                                        put("description", "The SELECT SQL query to execute.")
                                    }
                                }
                                putJsonArray("required") { add("sql") }
                            }
                        }
                        addJsonObject {
                            put("name", "read_google_sheet")
                            put("description", "Reads rows from a Google Sheet given spreadsheetId and range.")
                            putJsonObject("parameters") {
                                put("type", "OBJECT")
                                putJsonObject("properties") {
                                    putJsonObject("spreadsheetId") { put("type", "STRING") }
                                    putJsonObject("range") { put("type", "STRING") }
                                }
                                putJsonArray("required") { add("spreadsheetId"); add("range") }
                            }
                        }
                        addJsonObject {
                            put("name", "append_google_sheet")
                            put("description", "Appends row values to a Google Sheet given spreadsheetId, range, and values.")
                            putJsonObject("parameters") {
                                put("type", "OBJECT")
                                putJsonObject("properties") {
                                    putJsonObject("spreadsheetId") { put("type", "STRING") }
                                    putJsonObject("range") { put("type", "STRING") }
                                    putJsonObject("values") {
                                        put("type", "ARRAY")
                                        putJsonObject("items") { put("type", "STRING") }
                                    }
                                }
                                putJsonArray("required") { add("spreadsheetId"); add("range"); add("values") }
                            }
                        }
                        addJsonObject {
                            put("name", "search_hr_emails")
                            put("description", "Searches HR emails in Gmail using a query (e.g. from:hr@adhikarindia.org).")
                            putJsonObject("parameters") {
                                put("type", "OBJECT")
                                putJsonObject("properties") {
                                    putJsonObject("query") { put("type", "STRING") }
                                }
                                putJsonArray("required") { add("query") }
                            }
                        }
                    }
                }
            }

            val contentsList = mutableListOf<JsonObject>()
            contentsList.add(
                buildJsonObject {
                    put("role", "user")
                    putJsonArray("parts") {
                        addJsonObject { put("text", question) }
                    }
                }
            )

            var stepCount = 0
            var lastExecutedTool: String? = null

            while (stepCount < 5) {
                stepCount++

                val requestBody = buildJsonObject {
                    put("tools", toolsJson)
                    put("contents", JsonArray(contentsList))
                    putJsonObject("generationConfig") {
                        put("temperature", 0.2)
                    }
                }.toString()

                val conn = (URI(geminiUrl).toURL().openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                    connectTimeout = 10000
                    readTimeout = 25000
                    doOutput = true
                }

                conn.outputStream.use { it.write(requestBody.toByteArray(Charsets.UTF_8)) }
                if (conn.responseCode != 200) {
                    val errDetail = conn.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: "No error body"
                    return@withContext AskResponse(answer = "Gemini API error HTTP ${conn.responseCode}: $errDetail")
                }

                val responseText = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                val root = jsonParser.parseToJsonElement(responseText).jsonObject
                val candidate = root["candidates"]?.jsonArray?.firstOrNull()?.jsonObject
                val content = candidate?.get("content")?.jsonObject
                val parts = content?.get("parts")?.jsonArray

                val functionCallPart = parts?.firstOrNull { it.jsonObject.containsKey("functionCall") }?.jsonObject
                if (functionCallPart != null) {
                    val fc = functionCallPart["functionCall"]?.jsonObject
                    val toolName = fc?.get("name")?.jsonPrimitive?.content.orEmpty()
                    val args = fc?.get("args")?.jsonObject ?: buildJsonObject {}
                    lastExecutedTool = toolName

                    contentsList.add(
                        buildJsonObject {
                            put("role", "model")
                            put("parts", parts)
                        }
                    )

                    val toolUrl = URI("$mcpBaseUrl/$toolName").toURL()
                    val toolConn = (toolUrl.openConnection() as HttpURLConnection).apply {
                        requestMethod = if (toolName == "get_database_schema") "GET" else "POST"
                        setRequestProperty("Authorization", "Bearer $mcpApiKey")
                        setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                        connectTimeout = 10000
                        readTimeout = 15000
                        if (toolName != "get_database_schema") doOutput = true
                    }

                    if (toolName != "get_database_schema") {
                        toolConn.outputStream.use { it.write(args.toString().toByteArray(Charsets.UTF_8)) }
                    }

                    val toolRespText = try {
                        (if (toolConn.responseCode in 200..299) toolConn.inputStream else toolConn.errorStream)
                            ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: "{}"
                    } catch (_: Exception) { "{}" }

                    val parsedElement = try {
                        jsonParser.parseToJsonElement(toolRespText)
                    } catch (_: Exception) {
                        JsonPrimitive(toolRespText)
                    }

                    val responseObj = if (parsedElement is JsonObject) {
                        parsedElement
                    } else {
                        buildJsonObject { put("result", parsedElement) }
                    }

                    contentsList.add(
                        buildJsonObject {
                            put("role", "function")
                            putJsonArray("parts") {
                                addJsonObject {
                                    putJsonObject("functionResponse") {
                                        put("name", toolName)
                                        put("response", responseObj)
                                    }
                                }
                            }
                        }
                    )
                    continue
                }

                val replyText = parts?.firstOrNull()?.jsonObject?.get("text")?.jsonPrimitive?.content.orEmpty()
                return@withContext AskResponse(
                    answer = replyText.ifBlank { "No response generated from AI assistant." },
                    toolExecuted = lastExecutedTool
                )
            }

            AskResponse(answer = "AI Assistant reached maximum execution steps without final reply.", toolExecuted = lastExecutedTool)
        } catch (e: Exception) {
            AskResponse(answer = "AI Assistant error: ${e.message}")
        }
    }
}