package com.example

import com.openhtmltopdf.pdfboxout.PdfRendererBuilder
import java.io.ByteArrayOutputStream
import java.util.Base64

object LetterPdfService {

    private val bgBase64: String by lazy {
        val bgBytes = this::class.java.classLoader
            .getResourceAsStream("static/LHAdhikarS_page-0001.jpg")
            ?.use { it.readBytes() }
            ?: error("LHAdhikarS_page-0001.jpg not found in src/main/resources/static/!")
        Base64.getEncoder().encodeToString(bgBytes)
    }

    private val signBase64: String by lazy {
        val signBytes = this::class.java.classLoader
            .getResourceAsStream("static/hr_sign.png")
            ?.use { it.readBytes() }
        if (signBytes != null && signBytes.isNotEmpty()) {
            Base64.getEncoder().encodeToString(signBytes)
        } else {
            ""
        }
    }

    private val presidentSignBase64: String by lazy {
        try {
            val signBytes = this::class.java.classLoader
                .getResourceAsStream("static/presidentsir.png")
                ?.use { it.readBytes() }
            if (signBytes != null && signBytes.isNotEmpty()) {
                Base64.getEncoder().encodeToString(signBytes)
            } else {
                ""
            }
        } catch (_: Exception) {
            ""
        }
    }

    fun generateLetterPdf(
        formattedHtmlBody: String,
        refNo: String,
        date: String,
        secretCode: String = ""
    ): ByteArray {
        var html = this::class.java.classLoader
            .getResource("templates/adhikar_letterhead.html")
            ?.readText(Charsets.UTF_8)
            ?: error("adhikar_letterhead.html not found in src/main/resources/templates/!")

        val signDataUri = if (signBase64.isNotBlank()) "data:image/png;base64,$signBase64" else ""
        val presidentSignDataUri = if (presidentSignBase64.isNotBlank()) "data:image/png;base64,$presidentSignBase64" else ""

        val bodyWithSign = formattedHtmlBody
            .replace("{{signBase64}}", signDataUri)
            .replace("{{signatureImg}}", if (signDataUri.isNotBlank()) "<img src=\"$signDataUri\" alt=\"Signature\" style=\"height: 40px; width: auto;\" />" else "")
            .replace("{{HR_MANAGER_SIGNATURE}}", signDataUri)
            .replace("{{PRESIDENT_SIGNATURE}}", presidentSignDataUri)

        val hasOwnHeader = formattedHtmlBody.contains("Ref No", ignoreCase = true) ||
            formattedHtmlBody.contains("Dept", ignoreCase = true) ||
            formattedHtmlBody.contains("Date:", ignoreCase = true) ||
            formattedHtmlBody.contains("Date-", ignoreCase = true) ||
            formattedHtmlBody.contains("APPOINTMENT LETTER", ignoreCase = true) ||
            formattedHtmlBody.contains("OFFER LETTER", ignoreCase = true) ||
            formattedHtmlBody.contains("Adhikar Finance", ignoreCase = true)

        val headerBlock = if (hasOwnHeader) {
            ""
        } else {
            """
            <div style="text-align: center; margin-bottom: 10px; padding-bottom: 5px;">
                <img src="${BrandAssets.logoDataUri}" alt="Adhikar Logo" style="height: 40px; width: auto;" />
                <div style="font-size: 14px; font-weight: bold; color: #E65100; margin-top: 4px;">Adhikar Finance</div>
            </div>
            <table class="meta-table">
                <tr>
                    <td style="text-align:right;">Date: $date</td>
                </tr>
            </table>
            """.trimIndent()
        }

        val qrTopRight = if (secretCode.isNotBlank()) {
            val qrUri = BrandAssets.generateQrDataUri(secretCode)
            if (qrUri.isNotBlank()) """<div style="position: fixed; top: 6mm; right: 10mm; z-index: -1; opacity: 0.35; margin: 0; padding: 0;"><img src="$qrUri" alt="QR" style="width: 34px; height: 34px; display: block; border: none;" /></div>""" else ""
        } else {
            ""
        }

        val secretCodeFooter = if (secretCode.isNotBlank()) {
            """<div style="width: 100%; text-align: right; font-size: 9px; color: #6B7280; letter-spacing: 0.6px; margin-top: 8px; border: none;">$secretCode</div>"""
        } else {
            ""
        }

        html = html
            .replace("{{qrTopRight}}", qrTopRight)
            .replace("{{headerBlock}}", headerBlock)
            .replace("{{bgBase64}}", bgBase64)
            .replace("{{formattedHtmlBody}}", bodyWithSign)
            .replace("{{secretCodeFooter}}", secretCodeFooter)

        val doc = org.jsoup.Jsoup.parse(html)
        doc.outputSettings()
            .syntax(org.jsoup.nodes.Document.OutputSettings.Syntax.xml)
            .escapeMode(org.jsoup.nodes.Entities.EscapeMode.xhtml)
            .charset(Charsets.UTF_8)
            .prettyPrint(false)

        doc.body().select("style").forEach { styleEl ->
            val cleanedCss = styleEl.data()
                .replace(Regex("@page\\s*\\{[^}]*\\}", RegexOption.IGNORE_CASE), "")
            if (cleanedCss.isNotBlank()) {
                styleEl.text(cleanedCss)
                doc.head().appendChild(styleEl)
            } else {
                styleEl.remove()
            }
        }

        val validHtml = doc.html()
            .replace(Regex("(?i)<!doctype\\s+html>"), "")
            .replace("/*<![CDATA[*/", "")
            .replace("/*]]>*/", "")
            .replace("<![CDATA[", "")
            .replace("]]>", "")
            .trim()

        val outputStream = ByteArrayOutputStream()
        PdfRendererBuilder()
            .useFastMode()
            .withHtmlContent(validHtml, null)
            .toStream(outputStream)
            .run()

        return outputStream.toByteArray()
    }
}