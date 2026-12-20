package com.example

import com.google.api.client.googleapis.javanet.GoogleNetHttpTransport
import com.google.api.client.http.ByteArrayContent
import com.google.api.client.http.FileContent
import com.google.api.client.json.gson.GsonFactory
import com.google.api.services.drive.Drive
import com.google.api.services.drive.model.File as DriveFile
import com.google.auth.http.HttpCredentialsAdapter
import com.google.auth.oauth2.UserCredentials
import java.io.ByteArrayOutputStream
import java.io.File as JavaFile

data class DriveItem(
    val id: String,
    val name: String,
    val mimeType: String,
    val sizeBytes: Long,
    val viewUrl: String,
    val downloadUrl: String,
    val modifiedTime: String
)

class GoogleDriveService @JvmOverloads constructor(
    private val clientId: String,
    private val clientSecret: String,
    private val refreshToken: String,
    private val rootFolderIdOverride: String = System.getenv("STAFF_DOCS_ROOT_FOLDER_ID")?.trim().orEmpty()
) {
    private val applicationName = "AdhikarHR Drive Service"

    companion object {
        private const val FOLDER_MIME = "application/vnd.google-apps.folder"
        private const val DEFAULT_ROOT_NAME = "AdhikarHR"

        fun fromEnv(): GoogleDriveService {
            val clientId = System.getenv("GOOGLE_CLIENT_ID")?.trim().orEmpty()
            val clientSecret = System.getenv("GOOGLE_CLIENT_SECRET")?.trim().orEmpty()
            val refreshToken = System.getenv("GOOGLE_REFRESH_TOKEN")?.trim().orEmpty()
            val rootId = System.getenv("STAFF_DOCS_ROOT_FOLDER_ID")?.trim().orEmpty()
            if (clientId.isBlank() || clientSecret.isBlank() || refreshToken.isBlank()) {
                throw IllegalStateException(
                    "Missing GOOGLE_CLIENT_ID, GOOGLE_CLIENT_SECRET, or GOOGLE_REFRESH_TOKEN environment variables"
                )
            }
            return GoogleDriveService(clientId, clientSecret, refreshToken, rootId)
        }
    }

    @Volatile
    private var cachedDrive: Drive? = null

    @Volatile
    private var cachedRootFolderId: String? = null

    private fun getDriveService(): Drive {
        cachedDrive?.let { return it }
        synchronized(this) {
            cachedDrive?.let { return it }
            val credentials = UserCredentials.newBuilder()
                .setClientId(clientId)
                .setClientSecret(clientSecret)
                .setRefreshToken(refreshToken)
                .build()

            val transport = GoogleNetHttpTransport.newTrustedTransport()
            val jsonFactory = GsonFactory.getDefaultInstance()

            val drive = Drive.Builder(transport, jsonFactory, HttpCredentialsAdapter(credentials))
                .setApplicationName(applicationName)
                .build()

            cachedDrive = drive
            return drive
        }
    }

    private fun escapeQuery(value: String): String =
        value.replace("\\", "\\\\").replace("'", "\\'")

    private fun DriveFile.toDriveItem(): DriveItem {
        val fileId = this.id.orEmpty()
        return DriveItem(
            id = fileId,
            name = this.name.orEmpty(),
            mimeType = this.mimeType.orEmpty(),
            sizeBytes = this.getSize() ?: 0L,
            viewUrl = this.webViewLink ?: "https://drive.google.com/file/d/$fileId/view",
            downloadUrl = this.webContentLink ?: "https://drive.google.com/uc?export=download&id=$fileId",
            modifiedTime = this.modifiedTime?.toStringRfc3339().orEmpty()
        )
    }

    fun resolveRootFolderId(): String {
        if (rootFolderIdOverride.isNotBlank()) return rootFolderIdOverride
        cachedRootFolderId?.let { return it }

        synchronized(this) {
            cachedRootFolderId?.let { return it }
            val drive = getDriveService()
            val q = "mimeType = '$FOLDER_MIME' and name = '${escapeQuery(DEFAULT_ROOT_NAME)}' and trashed = false"
            val result = drive.files().list()
                .setQ(q)
                .setSpaces("drive")
                .setPageSize(5)
                .setFields("files(id, name)")
                .execute()

            val foundId = result.files?.firstOrNull()?.id ?: run {
                val meta = DriveFile().apply {
                    name = DEFAULT_ROOT_NAME
                    mimeType = FOLDER_MIME
                }
                drive.files().create(meta).setFields("id").execute().id
            }

            cachedRootFolderId = foundId
            return foundId
        }
    }

    // Existing signature preserved for backward compatibility (streams file instead of readBytes)
    fun uploadFile(uploadFileObj: JavaFile, mimeType: String): String {
        val driveService = getDriveService()
        val folderId = resolveRootFolderId()

        val fileMetadata = DriveFile().apply {
            name = uploadFileObj.name
            parents = listOf(folderId)
        }
        val mediaContent = FileContent(mimeType, uploadFileObj)

        val uploadedFile = driveService.files().create(fileMetadata, mediaContent)
            .setFields("id, name")
            .execute()

        return "File uploaded successfully: ${uploadedFile.name} (ID: ${uploadedFile.id})"
    }

    fun findFolderExact(parentId: String, folderName: String): DriveItem? {
        val q = "'${escapeQuery(parentId)}' in parents " +
            "and mimeType = '$FOLDER_MIME' " +
            "and name = '${escapeQuery(folderName)}' " +
            "and trashed = false"

        val resp = getDriveService().files().list()
            .setQ(q)
            .setSpaces("drive")
            .setPageSize(10)
            .setFields("files(id, name, mimeType, size, webViewLink, modifiedTime)")
            .execute()

        val folder = resp.files?.firstOrNull() ?: return null
        val id = folder.id.orEmpty()
        return DriveItem(
            id = id,
            name = folder.name.orEmpty(),
            mimeType = FOLDER_MIME,
            sizeBytes = 0L,
            viewUrl = folder.webViewLink ?: "https://drive.google.com/drive/folders/$id",
            downloadUrl = "",
            modifiedTime = folder.modifiedTime?.toStringRfc3339().orEmpty()
        )
    }

    fun findOrCreateFolderExact(parentId: String, folderName: String): DriveItem {
        findFolderExact(parentId, folderName)?.let { return it }

        val meta = DriveFile().apply {
            name = folderName
            mimeType = FOLDER_MIME
            parents = listOf(parentId)
        }
        val created = getDriveService().files().create(meta)
            .setFields("id, name, mimeType, webViewLink, modifiedTime")
            .execute()

        val id = created.id.orEmpty()
        return DriveItem(
            id = id,
            name = created.name.orEmpty(),
            mimeType = FOLDER_MIME,
            sizeBytes = 0L,
            viewUrl = created.webViewLink ?: "https://drive.google.com/drive/folders/$id",
            downloadUrl = "",
            modifiedTime = created.modifiedTime?.toStringRfc3339().orEmpty()
        )
    }

    fun listFilesInFolder(folderId: String): List<DriveItem> {
        val q = "'${escapeQuery(folderId)}' in parents " +
            "and mimeType != '$FOLDER_MIME' " +
            "and trashed = false"

        val items = mutableListOf<DriveItem>()
        var pageToken: String? = null

        do {
            val req = getDriveService().files().list()
                .setQ(q)
                .setSpaces("drive")
                .setPageSize(100)
                .setFields("nextPageToken, files(id, name, mimeType, size, webViewLink, webContentLink, modifiedTime)")
            if (!pageToken.isNullOrBlank()) req.pageToken = pageToken

            val resp = req.execute()
            resp.files?.forEach { items.add(it.toDriveItem()) }
            pageToken = resp.nextPageToken
        } while (!pageToken.isNullOrBlank())

        return items.sortedBy { it.name.lowercase() }
    }

    fun downloadFileBytes(fileId: String): ByteArray {
        val out = ByteArrayOutputStream()
        getDriveService().files().get(fileId).executeMediaAndDownloadTo(out)
        return out.toByteArray()
    }

    fun uploadFile(folderId: String, fileName: String, mimeType: String, bytes: ByteArray): DriveItem {
        val meta = DriveFile().apply {
            name = fileName
            parents = listOf(folderId)
        }
        val content = ByteArrayContent(mimeType, bytes)
        val created = getDriveService().files().create(meta, content)
            .setFields("id, name, mimeType, size, webViewLink, webContentLink, modifiedTime")
            .execute()
        return created.toDriveItem()
    }

    fun upsertTextFile(folderId: String, fileName: String, text: String): DriveItem {
        val q = "'${escapeQuery(folderId)}' in parents " +
            "and name = '${escapeQuery(fileName)}' " +
            "and mimeType != '$FOLDER_MIME' " +
            "and trashed = false"

        val existing = getDriveService().files().list()
            .setQ(q)
            .setSpaces("drive")
            .setPageSize(5)
            .setFields("files(id, name)")
            .execute()
            .files
            ?.firstOrNull()

        val bytes = text.toByteArray(Charsets.UTF_8)
        val content = ByteArrayContent("text/plain; charset=UTF-8", bytes)

        return if (existing != null && !existing.id.isNullOrBlank()) {
            val updated = getDriveService().files().update(
                existing.id,
                DriveFile().apply { name = fileName },
                content
            )
                .setFields("id, name, mimeType, size, webViewLink, webContentLink, modifiedTime")
                .execute()
            updated.toDriveItem()
        } else {
            uploadFile(folderId, fileName, "text/plain; charset=UTF_8", bytes)
        }
    }

fun moveAndRenameFile(
        fileId: String,
        fromParentId: String,
        toParentId: String,
        newName: String
    ): DriveItem {
        val meta = DriveFile().apply {
            name = newName
        }
        val req = getDriveService().files().update(fileId, meta)
            .setAddParents(toParentId)
            .setFields("id, name, mimeType, size, webViewLink, webContentLink, modifiedTime")

        if (fromParentId.isNotBlank() && fromParentId != toParentId) {
            req.setRemoveParents(fromParentId)
        }

        return req.execute().toDriveItem()
    }
}