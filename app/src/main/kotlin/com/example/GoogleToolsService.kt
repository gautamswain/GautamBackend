package com.example

import com.google.api.client.googleapis.javanet.GoogleNetHttpTransport
import com.google.api.client.http.HttpRequestInitializer
import com.google.api.client.json.gson.GsonFactory
import com.google.api.services.gmail.Gmail
import com.google.api.services.gmail.GmailScopes
import com.google.api.services.sheets.v4.Sheets
import com.google.api.services.sheets.v4.SheetsScopes
import com.google.api.services.sheets.v4.model.ValueRange
import com.google.auth.http.HttpCredentialsAdapter
import com.google.auth.oauth2.GoogleCredentials
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object GoogleToolsService {
    private val jsonFactory = GsonFactory.getDefaultInstance()

    private fun getCredentials(): GoogleCredentials? {
        return try {
            val envCredentials = System.getenv("GOOGLE_CREDENTIALS_JSON")
                ?.takeIf { it.isNotBlank() }
                ?: System.getenv("GOOGLE_SERVICE_ACCOUNT_JSON")?.takeIf { it.isNotBlank() }

            val inputStream = if (envCredentials != null) {
                envCredentials.byteInputStream()
            } else {
                Thread.currentThread().contextClassLoader.getResourceAsStream("credentials.json")
            }
            if (inputStream != null) {
                GoogleCredentials.fromStream(inputStream)
                    .createScoped(listOf(SheetsScopes.SPREADSHEETS, GmailScopes.GMAIL_READONLY))
            } else null
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    suspend fun readGoogleSheet(spreadsheetId: String, range: String): Map<String, Any> = withContext(Dispatchers.IO) {
        try {
            val credentials = getCredentials() ?: return@withContext mapOf("isError" to true, "error" to "Google credentials missing")
            val httpTransport = GoogleNetHttpTransport.newTrustedTransport()
            val requestInitializer = HttpRequestInitializer { httpRequest ->
                HttpCredentialsAdapter(credentials).initialize(httpRequest)
                httpRequest.connectTimeout = 10000
                httpRequest.readTimeout = 10000
            }
            val service = Sheets.Builder(httpTransport, jsonFactory, requestInitializer)
                .setApplicationName("Ktor MCP Sheets Reader")
                .build()

            val response = service.spreadsheets().values().get(spreadsheetId, range).execute()
            val rows = response.getValues() ?: emptyList()
            mapOf("isError" to false, "rows" to rows)
        } catch (e: Exception) {
            mapOf("isError" to true, "error" to (e.message ?: "Failed to read Google Sheet"))
        }
    }

    suspend fun appendGoogleSheet(spreadsheetId: String, range: String, values: List<Any>): Map<String, Any> = withContext(Dispatchers.IO) {
        try {
            val credentials = getCredentials() ?: return@withContext mapOf("isError" to true, "error" to "Google credentials missing")
            val httpTransport = GoogleNetHttpTransport.newTrustedTransport()
            val requestInitializer = HttpRequestInitializer { httpRequest ->
                HttpCredentialsAdapter(credentials).initialize(httpRequest)
                httpRequest.connectTimeout = 10000
                httpRequest.readTimeout = 10000
            }
            val service = Sheets.Builder(httpTransport, jsonFactory, requestInitializer)
                .setApplicationName("Ktor MCP Sheets Appender")
                .build()

            val body = ValueRange().setValues(listOf(values))
            val result = service.spreadsheets().values()
                .append(spreadsheetId, range, body)
                .setValueInputOption("USER_ENTERED")
                .execute()

            mapOf("isError" to false, "status" to "success", "updates" to (result.updates?.updatedCells ?: 0))
        } catch (e: Exception) {
            mapOf("isError" to true, "error" to (e.message ?: "Failed to append to Google Sheet"))
        }
    }

    suspend fun searchHrEmails(query: String): Map<String, Any> = withContext(Dispatchers.IO) {
        try {
            val credentials = getCredentials() ?: return@withContext mapOf("isError" to true, "error" to "Google credentials missing")
            val httpTransport = GoogleNetHttpTransport.newTrustedTransport()
            val requestInitializer = HttpRequestInitializer { httpRequest ->
                HttpCredentialsAdapter(credentials).initialize(httpRequest)
                httpRequest.connectTimeout = 10000
                httpRequest.readTimeout = 10000
            }
            val service = Gmail.Builder(httpTransport, jsonFactory, requestInitializer)
                .setApplicationName("Ktor MCP Gmail Search")
                .build()

            val listResponse = service.users().messages().list("me").setQ(query).setMaxResults(10L).execute()
            val messages = listResponse.messages ?: emptyList()

            val emailList = mutableListOf<Map<String, String>>()
            for (msgRef in messages) {
                val msg = service.users().messages().get("me", msgRef.id).setFormat("metadata")
                    .setMetadataHeaders(listOf("Subject", "From", "Date")).execute()
                val headers = msg.payload?.headers ?: emptyList()
                val subject = headers.firstOrNull { it.name.equals("Subject", true) }?.value ?: ""
                val sender = headers.firstOrNull { it.name.equals("From", true) }?.value ?: ""
                val date = headers.firstOrNull { it.name.equals("Date", true) }?.value ?: ""
                val snippet = msg.snippet ?: ""

                emailList.add(
                    mapOf(
                        "subject" to subject,
                        "sender" to sender,
                        "date" to date,
                        "snippet" to snippet
                    )
                )
            }

            mapOf("isError" to false, "emails" to emailList)
        } catch (e: Exception) {
            mapOf("isError" to true, "error" to (e.message ?: "Failed to search Gmail emails"))
        }
    }
}