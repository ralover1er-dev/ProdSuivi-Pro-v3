package com.example

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.FileProvider
import com.example.ui.theme.MyApplicationTheme
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {
    private var webView: WebView? = null
    var lastContainerJson: String? = null
    var pendingImportJson: String? = null
    private var pendingBackupJson: String? = null
    private var pendingBackupFileName: String = "ProdSuivi_Sauvegarde.json"

    private val createBackupLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        val json = pendingBackupJson
        if (uri != null && !json.isNullOrBlank()) {
            try {
                contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(json.toByteArray(Charsets.UTF_8))
                }
                syncLocalBackup(json)
                Toast.makeText(this, "Sauvegarde enregistrée sur votre téléphone !", Toast.LENGTH_LONG).show()
                notifyBackupSaved(true, pendingBackupFileName)
            } catch (e: Exception) {
                Log.e("MainActivity", "Erreur sauvegarde SAF", e)
                Toast.makeText(this, "Erreur sauvegarde : ${e.localizedMessage}", Toast.LENGTH_LONG).show()
                notifyBackupSaved(false, pendingBackupFileName)
            }
        }
        pendingBackupJson = null
    }

    private val openBackupLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        try {
            contentResolver.openInputStream(uri)?.use { inputStream ->
                val bytes = inputStream.readBytes()
                val textUtf8 = String(bytes, Charsets.UTF_8)
                val extractedJson = if (textUtf8.contains("###PRODSUIVI_DATA###")) {
                    val textLatin = String(bytes, Charsets.ISO_8859_1)
                    val startTag = "###PRODSUIVI_DATA###"
                    val endTag = "###END###"
                    val startIdx = textLatin.indexOf(startTag)
                    val endIdx = if (startIdx != -1) textLatin.indexOf(endTag, startIdx + startTag.length) else -1
                    if (startIdx != -1 && endIdx != -1) {
                        val raw = textLatin.substring(startIdx + startTag.length, endIdx)
                        String(raw.toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8)
                    } else null
                } else {
                    textUtf8
                }

                if (!extractedJson.isNullOrBlank()) {
                    val escaped = JSONObject.quote(extractedJson)
                    webView?.post {
                        webView?.evaluateJavascript(
                            "if (typeof window.restaurerSauvegardeTelephone === 'function') { window.restaurerSauvegardeTelephone($escaped); }",
                            null
                        )
                    }
                } else {
                    Toast.makeText(this, "Fichier de sauvegarde invalide", Toast.LENGTH_LONG).show()
                }
            }
        } catch (e: Exception) {
            Log.e("MainActivity", "Erreur lecture sauvegarde", e)
            Toast.makeText(this, "Impossible de lire le fichier : ${e.localizedMessage}", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        handlePdfIntent(intent)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                webView?.let { wv ->
                    wv.evaluateJavascript(
                        """
                        (function() {
                            if (typeof currentView !== 'undefined') {
                                if (currentView === 'product-detail') {
                                    navigateTo('container-detail', currentContainerId);
                                    return true;
                                } else if (currentView === 'container-detail') {
                                    navigateTo('containers');
                                    return true;
                                } else if (currentView === 'profile' || currentView === 'containers') {
                                    navigateTo('dashboard');
                                    return true;
                                }
                            }
                            return false;
                        })();
                        """.trimIndent()
                    ) { result ->
                        if (result != "true") {
                            isEnabled = false
                            onBackPressedDispatcher.onBackPressed()
                            isEnabled = true
                        }
                    }
                } ?: run {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                    isEnabled = true
                }
            }
        })

        setContent {
            MyApplicationTheme {
                Surface(
                    modifier = Modifier
                        .fillMaxSize()
                        .statusBarsPadding()
                        .navigationBarsPadding()
                        .imePadding(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    WebAppScreen(
                        activity = this,
                        onWebViewCreated = { wv ->
                            webView = wv
                        }
                    )
                }
            }
        }
    }

    private fun formatFrNumber(value: Double, decimals: Int = 1): String {
        val symbols = java.text.DecimalFormatSymbols(Locale.FRANCE).apply {
            groupingSeparator = ' '
            decimalSeparator = ','
        }
        val pattern = if (decimals <= 0) "#,##0" else "#,##0." + "0".repeat(decimals)
        return java.text.DecimalFormat(pattern, symbols).format(value)
    }

    private fun formatFCFA(amount: Double): String {
        return "${formatFrNumber(Math.round(amount).toDouble(), 0)} FCFA"
    }

    private fun parseDateSafe(raw: String?): Date? {
        if (raw.isNullOrBlank()) return null
        val trimmed = raw.trim()
        val formats = listOf(
            SimpleDateFormat("yyyy-MM-dd", Locale.US),
            SimpleDateFormat("dd/MM/yyyy", Locale.FRANCE),
            SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.FRANCE)
        )
        for (fmt in formats) {
            try {
                fmt.isLenient = false
                val d = fmt.parse(trimmed)
                if (d != null) return d
            } catch (_: Exception) {
            }
        }
        return null
    }

    private fun resolvePeriodLabel(obj: JSONObject?, productsArray: JSONArray?): String {
        val explicit = obj?.optString("periode", "")?.trim()
        if (!explicit.isNullOrBlank()) return explicit
        val dates = mutableListOf<Date>()
        parseDateSafe(obj?.optString("createdAt"))?.let { dates.add(it) }
        if (productsArray != null) {
            for (i in 0 until productsArray.length()) {
                val p = productsArray.optJSONObject(i) ?: continue
                val weighings = p.optJSONArray("weighings")
                if (weighings != null) {
                    for (j in 0 until weighings.length()) {
                        parseDateSafe(weighings.optJSONObject(j)?.optString("date"))?.let { dates.add(it) }
                    }
                }
                val avances = p.optJSONArray("avances")
                if (avances != null) {
                    for (j in 0 until avances.length()) {
                        val a = avances.optJSONObject(j)
                        parseDateSafe(a?.optString("isoDate") ?: a?.optString("date"))?.let { dates.add(it) }
                    }
                }
            }
        }
        val outFmt = SimpleDateFormat("dd/MM/yyyy", Locale.FRANCE)
        if (dates.isEmpty()) {
            val today = outFmt.format(Date())
            return "$today - $today"
        }
        val minDate = dates.minByOrNull { it.time }!!
        val maxDate = dates.maxByOrNull { it.time }!!
        return "${outFmt.format(minDate)} - ${outFmt.format(maxDate)}"
    }

    private fun truncateText(text: String, maxChars: Int): String {
        return if (text.length <= maxChars) text else text.take(maxChars - 1) + "…"
    }

    /**
     * Native PDF generation using android.graphics.pdf.PdfDocument
     * Supports AJOUT 5 Global Multi-Products PDF (and single-product PDF)
     * Saves to MediaStore.Downloads.EXTERNAL_CONTENT_URI on Android Q+
     * and opens via Intent.ACTION_VIEW + FLAG_GRANT_READ_URI_PERMISSION.
     */
    fun generatePdf(containerJson: String? = null) {
        if (!containerJson.isNullOrBlank()) {
            lastContainerJson = containerJson
        }
        val jsonToParse = if (!containerJson.isNullOrBlank()) containerJson else lastContainerJson

        var containerObj: JSONObject? = null
        var containerName = "Mon Conteneur"
        var producer = "Responsable Export"
        var phone = ""
        var isClosed = false
        var reportMode = "global"
        var productsArray: JSONArray? = null

        if (!jsonToParse.isNullOrBlank()) {
            try {
                val obj = JSONObject(jsonToParse)
                containerObj = obj
                containerName = obj.optString("nom").takeIf { it.isNotBlank() }
                    ?: obj.optString("name", "Mon Conteneur")
                producer = obj.optString("producerName").takeIf { it.isNotBlank() }
                    ?: obj.optString("producteur").takeIf { it.isNotBlank() }
                    ?: obj.optString("responsable").takeIf { it.isNotBlank() }
                    ?: "Responsable Export"
                phone = obj.optString("producerPhone").takeIf { it.isNotBlank() }
                    ?: obj.optString("telephone", "")
                isClosed = obj.optBoolean("closed", obj.optBoolean("cloture", false))
                reportMode = obj.optString("reportMode", "global")
                productsArray = obj.optJSONArray("products") ?: obj.optJSONArray("listeProduits")
            } catch (e: Exception) {
                Log.w("MainActivity", "Error parsing container json", e)
            }
        }

        val periodLabel = resolvePeriodLabel(containerObj, productsArray)
        val respDisplay = if (phone.isNotBlank()) "$producer ($phone)" else producer

        data class AvanceRow(val date: String, val isoDate: String, val montant: Double, val note: String)
        data class GlobalProdRow(
            val name: String,
            val totalKg: Double,
            val cartons: Double,
            val prixKilo: Double,
            val montant: Double
        )

        val productRows = mutableListOf<GlobalProdRow>()
        val allAvances = mutableListOf<AvanceRow>()
        var totalKg = 0.0
        var totalCartons = 0.0
        var montantTotalGeneral = 0.0
        var totalAvancesGlobal = 0.0

        if (productsArray != null && productsArray.length() > 0) {
            for (i in 0 until productsArray.length()) {
                val p = productsArray.optJSONObject(i) ?: continue
                val pName = p.optString("nom").takeIf { it.isNotBlank() }
                    ?: p.optString("name", "Produit ${i + 1}")
                val pMass = when {
                    p.has("masse") -> p.optDouble("masse", 0.0)
                    p.has("mass") -> p.optDouble("mass", 0.0)
                    p.has("realise") -> p.optDouble("realise", 0.0)
                    p.has("poids") -> p.optDouble("poids", 0.0)
                    else -> 0.0
                }
                val pCtnW = when {
                    p.has("cartonWeight") -> p.optDouble("cartonWeight", 20.0)
                    p.has("poidsCtn") -> p.optDouble("poidsCtn", 20.0)
                    else -> 20.0
                }.coerceAtLeast(0.1)
                val pCartons = pMass / pCtnW
                val pPrixKilo = p.optDouble("prixKilo", 0.0).coerceAtLeast(0.0)
                val pMontant = pMass * pPrixKilo

                totalKg += pMass
                totalCartons += pCartons
                montantTotalGeneral += pMontant
                productRows.add(GlobalProdRow(pName, pMass, pCartons, pPrixKilo, pMontant))

                val pAvances = p.optJSONArray("avances")
                if (pAvances != null) {
                    for (j in 0 until pAvances.length()) {
                        val av = pAvances.optJSONObject(j) ?: continue
                        val avMontant = av.optDouble("montant", 0.0)
                        val avDate = av.optString("date", SimpleDateFormat("dd/MM/yyyy", Locale.FRANCE).format(Date()))
                        val avIso = av.optString("isoDate", "")
                        val rawNote = av.optString("note", "").trim()
                        val avNote = if (reportMode == "single") {
                            rawNote.ifBlank { "-" }
                        } else {
                            if (rawNote.isNotBlank()) "$rawNote ($pName)" else pName
                        }
                        totalAvancesGlobal += avMontant
                        allAvances.add(AvanceRow(avDate, avIso, avMontant, avNote))
                    }
                }
            }
        }
        allAvances.sortBy { it.isoDate.ifBlank { it.date } }

        val document = PdfDocument()
        try {
            var pageNumber = 1
            var page = document.startPage(PdfDocument.PageInfo.Builder(595, 842, pageNumber).create())
            var canvas = page.canvas

            val paint = Paint()
            val textPaint = Paint().apply {
                isAntiAlias = true
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
            }

            fun newPage(): Float {
                document.finishPage(page)
                pageNumber++
                page = document.startPage(PdfDocument.PageInfo.Builder(595, 842, pageNumber).create())
                canvas = page.canvas
                paint.style = Paint.Style.FILL
                return 32f
            }

            // 1. Header Banner : COMACAM SUARL
            paint.style = Paint.Style.FILL
            paint.color = Color.rgb(22, 101, 52)
            canvas.drawRect(0f, 0f, 595f, 78f, paint)

            textPaint.textAlign = Paint.Align.LEFT
            textPaint.color = Color.WHITE
            textPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textPaint.textSize = 16f
            canvas.drawText("COMACAM SUARL", 20f, 25f, textPaint)

            textPaint.textSize = 9.5f
            val subtitle = if (reportMode == "single" && productRows.isNotEmpty()) {
                "FICHE PRODUIT EXPORT - ${productRows.first().name.uppercase(Locale.FRANCE)}"
            } else {
                "RAPPORT GLOBAL CONTENEUR - PRODSUIVI PRO V3"
            }
            canvas.drawText(subtitle, 20f, 41f, textPaint)

            textPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
            textPaint.textSize = 8.8f
            canvas.drawText("Période : $periodLabel   |   N° Conteneur : $containerName", 20f, 58f, textPaint)

            // Status Badge
            paint.color = if (isClosed) Color.rgb(185, 28, 28) else Color.rgb(21, 128, 61)
            canvas.drawRoundRect(485f, 16f, 575f, 38f, 6f, 6f, paint)
            textPaint.color = Color.WHITE
            textPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textPaint.textSize = 8.5f
            textPaint.textAlign = Paint.Align.CENTER
            canvas.drawText(if (isClosed) "CLÔTURÉ" else "EN COURS", 530f, 30f, textPaint)
            textPaint.textAlign = Paint.Align.LEFT

            var y = 95f
            textPaint.color = Color.rgb(51, 65, 85)
            textPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
            textPaint.textSize = 8.5f
            canvas.drawText("Responsable / Équipe : $respDisplay   •   ${productRows.size} produit(s)", 20f, y, textPaint)

            y += 12f

            // Helper to draw Global Table Header
            fun drawGlobalTableHeader(atY: Float): Float {
                paint.style = Paint.Style.FILL
                paint.color = Color.rgb(22, 101, 52)
                canvas.drawRect(20f, atY, 575f, atY + 20f, paint)

                textPaint.color = Color.WHITE
                textPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                textPaint.textSize = 8f
                textPaint.textAlign = Paint.Align.LEFT
                canvas.drawText("Produit", 26f, atY + 13f, textPaint)
                textPaint.textAlign = Paint.Align.RIGHT
                canvas.drawText("Total Kg", 275f, atY + 13f, textPaint)
                canvas.drawText("Cartons", 350f, atY + 13f, textPaint)
                canvas.drawText("Prix/Kg (FCFA)", 452f, atY + 13f, textPaint)
                canvas.drawText("Montant (FCFA)", 569f, atY + 13f, textPaint)
                textPaint.textAlign = Paint.Align.LEFT
                return atY + 20f
            }

            if (reportMode == "single" && productsArray != null && productsArray.length() > 0) {
                // Single-product mode table (weighings breakdown)
                val singleP = productsArray.optJSONObject(0)!!
                val pCtnW = when {
                    singleP.has("cartonWeight") -> singleP.optDouble("cartonWeight", 20.0)
                    singleP.has("poidsCtn") -> singleP.optDouble("poidsCtn", 20.0)
                    else -> 20.0
                }.coerceAtLeast(0.1)
                val pPrix = singleP.optDouble("prixKilo", 0.0).coerceAtLeast(0.0)
                val weighings = singleP.optJSONArray("weighings")

                fun drawSingleHeader(atY: Float): Float {
                    paint.style = Paint.Style.FILL
                    paint.color = Color.rgb(22, 101, 52)
                    canvas.drawRect(20f, atY, 575f, atY + 20f, paint)
                    textPaint.color = Color.WHITE
                    textPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                    textPaint.textSize = 8f
                    textPaint.textAlign = Paint.Align.LEFT
                    canvas.drawText("#", 26f, atY + 13f, textPaint)
                    canvas.drawText("Date", 55f, atY + 13f, textPaint)
                    textPaint.textAlign = Paint.Align.RIGHT
                    canvas.drawText("Quantité (Kg)", 260f, atY + 13f, textPaint)
                    canvas.drawText("Cartons", 345f, atY + 13f, textPaint)
                    canvas.drawText("Prix/Kg", 448f, atY + 13f, textPaint)
                    canvas.drawText("Montant (FCFA)", 569f, atY + 13f, textPaint)
                    textPaint.textAlign = Paint.Align.LEFT
                    return atY + 20f
                }

                y = drawSingleHeader(y)
                val count = weighings?.length() ?: 0
                if (count == 0) {
                    textPaint.color = Color.rgb(30, 41, 59)
                    textPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
                    textPaint.textSize = 8f
                    canvas.drawText("1", 26f, y + 12f, textPaint)
                    canvas.drawText("-", 55f, y + 12f, textPaint)
                    textPaint.textAlign = Paint.Align.RIGHT
                    canvas.drawText("${formatFrNumber(totalKg, 1)} Kg", 260f, y + 12f, textPaint)
                    canvas.drawText(formatFrNumber(totalCartons, 1), 345f, y + 12f, textPaint)
                    canvas.drawText(formatFCFA(pPrix), 448f, y + 12f, textPaint)
                    canvas.drawText(formatFCFA(montantTotalGeneral), 569f, y + 12f, textPaint)
                    textPaint.textAlign = Paint.Align.LEFT
                    y += 18f
                } else {
                    for (i in 0 until count) {
                        if (y + 20f > 780f) {
                            y = drawSingleHeader(newPage())
                        }
                        val w = weighings!!.optJSONObject(i) ?: continue
                        val wKg = w.optDouble("mass", 0.0)
                        val wCtn = wKg / pCtnW
                        val wMontant = wKg * pPrix
                        if (i % 2 == 1) {
                            paint.color = Color.rgb(248, 250, 252)
                            canvas.drawRect(20f, y, 575f, y + 18f, paint)
                        }
                        textPaint.color = Color.rgb(30, 41, 59)
                        textPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
                        textPaint.textSize = 8f
                        canvas.drawText("${i + 1}", 26f, y + 12f, textPaint)
                        canvas.drawText(w.optString("date", "-"), 55f, y + 12f, textPaint)
                        textPaint.textAlign = Paint.Align.RIGHT
                        canvas.drawText("${formatFrNumber(wKg, 1)} Kg", 260f, y + 12f, textPaint)
                        canvas.drawText(formatFrNumber(wCtn, 1), 345f, y + 12f, textPaint)
                        canvas.drawText(formatFCFA(pPrix), 448f, y + 12f, textPaint)
                        textPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                        canvas.drawText(formatFCFA(wMontant), 569f, y + 12f, textPaint)
                        textPaint.textAlign = Paint.Align.LEFT
                        y += 18f
                    }
                }

                // Footer Total Produit
                if (y + 22f > 780f) y = newPage()
                paint.color = Color.rgb(22, 101, 52)
                canvas.drawRect(20f, y, 575f, y + 20f, paint)
                textPaint.color = Color.WHITE
                textPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                textPaint.textSize = 8.5f
                canvas.drawText("TOTAL PRODUIT", 55f, y + 13.5f, textPaint)
                textPaint.textAlign = Paint.Align.RIGHT
                canvas.drawText("${formatFrNumber(totalKg, 1)} Kg", 260f, y + 13.5f, textPaint)
                canvas.drawText(formatFrNumber(totalCartons, 1), 345f, y + 13.5f, textPaint)
                canvas.drawText(formatFCFA(pPrix), 448f, y + 13.5f, textPaint)
                canvas.drawText(formatFCFA(montantTotalGeneral), 569f, y + 13.5f, textPaint)
                textPaint.textAlign = Paint.Align.LEFT
                y += 20f
            } else {
                // 2. Global Multi-Product Table (1 row per product)
                y = drawGlobalTableHeader(y)
                if (productRows.isEmpty()) {
                    paint.color = Color.rgb(248, 250, 252)
                    canvas.drawRect(20f, y, 575f, y + 22f, paint)
                    textPaint.color = Color.rgb(100, 116, 139)
                    textPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.ITALIC)
                    textPaint.textSize = 8f
                    canvas.drawText("Aucun produit enregistré dans ce conteneur", 26f, y + 14f, textPaint)
                    y += 22f
                } else {
                    for (i in productRows.indices) {
                        if (y + 20f > 780f) {
                            y = drawGlobalTableHeader(newPage())
                        }
                        val row = productRows[i]
                        if (i % 2 == 1) {
                            paint.color = Color.rgb(248, 250, 252)
                            canvas.drawRect(20f, y, 575f, y + 18f, paint)
                        }
                        textPaint.color = Color.rgb(30, 41, 59)
                        textPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                        textPaint.textSize = 8f
                        textPaint.textAlign = Paint.Align.LEFT
                        canvas.drawText(truncateText(row.name, 30), 26f, y + 12f, textPaint)

                        textPaint.textAlign = Paint.Align.RIGHT
                        canvas.drawText("${formatFrNumber(row.totalKg, 1)} Kg", 275f, y + 12f, textPaint)
                        textPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
                        canvas.drawText(formatFrNumber(row.cartons, 1), 350f, y + 12f, textPaint)
                        canvas.drawText(formatFCFA(row.prixKilo), 452f, y + 12f, textPaint)
                        textPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                        canvas.drawText(formatFCFA(row.montant), 569f, y + 12f, textPaint)
                        textPaint.textAlign = Paint.Align.LEFT
                        y += 18f
                    }
                }

                // 3. Ligne TOTAL GÉNÉRAL en GRAS
                if (y + 22f > 780f) y = newPage()
                paint.color = Color.rgb(22, 101, 52)
                canvas.drawRect(20f, y, 575f, y + 21f, paint)
                textPaint.color = Color.WHITE
                textPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                textPaint.textSize = 8.5f
                textPaint.textAlign = Paint.Align.LEFT
                canvas.drawText("TOTAL GÉNÉRAL", 26f, y + 14f, textPaint)
                textPaint.textAlign = Paint.Align.RIGHT
                canvas.drawText("${formatFrNumber(totalKg, 1)} Kg", 275f, y + 14f, textPaint)
                canvas.drawText(formatFrNumber(totalCartons, 1), 350f, y + 14f, textPaint)
                canvas.drawText("-", 452f, y + 14f, textPaint)
                canvas.drawText(formatFCFA(montantTotalGeneral), 569f, y + 14f, textPaint)
                textPaint.textAlign = Paint.Align.LEFT
                y += 21f
            }

            // 4. SECTION PAIEMENT
            y += 14f
            if (y + 72f > 785f) y = newPage()

            paint.style = Paint.Style.FILL
            paint.color = Color.rgb(240, 253, 244)
            canvas.drawRoundRect(20f, y, 575f, y + 66f, 6f, 6f, paint)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1f
            paint.color = Color.rgb(187, 247, 208)
            canvas.drawRoundRect(20f, y, 575f, y + 66f, 6f, 6f, paint)
            paint.style = Paint.Style.FILL

            textPaint.color = Color.rgb(22, 101, 52)
            textPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textPaint.textSize = 9.5f
            canvas.drawText("SECTION PAIEMENT", 30f, y + 16f, textPaint)

            textPaint.color = Color.rgb(30, 41, 59)
            textPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
            textPaint.textSize = 8.8f
            canvas.drawText("Montant Total Général :", 30f, y + 31f, textPaint)
            textPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textPaint.textAlign = Paint.Align.RIGHT
            canvas.drawText(formatFCFA(montantTotalGeneral), 565f, y + 31f, textPaint)

            textPaint.textAlign = Paint.Align.LEFT
            textPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
            canvas.drawText("Avance(s) totale(s) déjà payée(s) :", 30f, y + 44f, textPaint)
            textPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textPaint.textAlign = Paint.Align.RIGHT
            canvas.drawText(formatFCFA(totalAvancesGlobal), 565f, y + 44f, textPaint)

            textPaint.textAlign = Paint.Align.LEFT
            textPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            canvas.drawText("RESTE À PAYER :", 30f, y + 58f, textPaint)

            val rawReste = montantTotalGeneral - totalAvancesGlobal
            val isTropPaye = totalAvancesGlobal > montantTotalGeneral && (totalAvancesGlobal - montantTotalGeneral) > 0.49
            val resteAPayer = if (rawReste > 0) rawReste else 0.0
            val isSolde = !isTropPaye && Math.round(resteAPayer) == 0L

            val resteLabel = when {
                isTropPaye -> {
                    textPaint.color = Color.rgb(29, 78, 216)
                    "0 FCFA (Trop-payé: ${formatFCFA(totalAvancesGlobal - montantTotalGeneral)})"
                }
                isSolde -> {
                    textPaint.color = Color.rgb(21, 128, 61)
                    "SOLDÉ"
                }
                else -> {
                    textPaint.color = Color.rgb(194, 65, 12)
                    formatFCFA(resteAPayer)
                }
            }
            textPaint.textAlign = Paint.Align.RIGHT
            canvas.drawText(resteLabel, 565f, y + 58f, textPaint)
            textPaint.textAlign = Paint.Align.LEFT

            // 5. DÉTAIL DES AVANCES
            y += 82f
            if (y + 38f > 785f) y = newPage()

            textPaint.color = Color.rgb(30, 41, 59)
            textPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textPaint.textSize = 9.5f
            canvas.drawText("DÉTAIL DES AVANCES (${allAvances.size})", 20f, y, textPaint)
            y += 6f

            if (allAvances.isEmpty()) {
                y += 12f
                textPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.ITALIC)
                textPaint.textSize = 8f
                textPaint.color = Color.rgb(100, 116, 139)
                canvas.drawText("Aucune avance enregistrée pour cette période.", 20f, y, textPaint)
                y += 12f
            } else {
                fun drawAvanceHeader(atY: Float): Float {
                    paint.color = Color.rgb(51, 65, 85)
                    canvas.drawRect(20f, atY, 575f, atY + 18f, paint)
                    textPaint.color = Color.WHITE
                    textPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                    textPaint.textSize = 8f
                    textPaint.textAlign = Paint.Align.LEFT
                    canvas.drawText("Date", 26f, atY + 12f, textPaint)
                    textPaint.textAlign = Paint.Align.RIGHT
                    canvas.drawText("Montant (FCFA)", 190f, atY + 12f, textPaint)
                    textPaint.textAlign = Paint.Align.LEFT
                    canvas.drawText("Note / Produit", 210f, atY + 12f, textPaint)
                    return atY + 18f
                }

                y = drawAvanceHeader(y)
                for (i in allAvances.indices) {
                    if (y + 18f > 785f) {
                        y = drawAvanceHeader(newPage())
                    }
                    val av = allAvances[i]
                    if (i % 2 == 1) {
                        paint.color = Color.rgb(248, 250, 252)
                        canvas.drawRect(20f, y, 575f, y + 16f, paint)
                    }
                    textPaint.color = Color.rgb(30, 41, 59)
                    textPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
                    textPaint.textSize = 7.8f
                    canvas.drawText(av.date, 26f, y + 11f, textPaint)
                    textPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                    textPaint.textAlign = Paint.Align.RIGHT
                    canvas.drawText(formatFCFA(av.montant), 190f, y + 11f, textPaint)
                    textPaint.textAlign = Paint.Align.LEFT
                    textPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
                    canvas.drawText(truncateText(av.note, 58), 210f, y + 11f, textPaint)
                    y += 16f
                }
            }

            // 6. Signatures & Date d'impression
            y += 22f
            if (y + 52f > 805f) y = newPage()

            val printDateStr = SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.FRANCE).format(Date())
            textPaint.color = Color.rgb(30, 41, 59)
            textPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textPaint.textSize = 8.5f
            canvas.drawText("Signature Patron", 20f, y, textPaint)
            canvas.drawText("Signature Chef d'équipe", 360f, y, textPaint)

            paint.color = Color.rgb(148, 163, 184)
            paint.strokeWidth = 1f
            canvas.drawLine(20f, y + 26f, 215f, y + 26f, paint)
            canvas.drawLine(360f, y + 26f, 575f, y + 26f, paint)

            textPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.ITALIC)
            textPaint.textSize = 7.5f
            textPaint.color = Color.rgb(100, 116, 139)
            canvas.drawText("Date d'impression : $printDateStr   •   COMACAM SUARL - ProdSuivi PRO V3", 20f, y + 42f, textPaint)

            document.finishPage(page)

            // Save PDF to Downloads via MediaStore on Android Q+, or direct file on older
            val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val safeContName = containerName.replace(Regex("[^a-zA-Z0-9_]"), "_").take(25)
            val displayName = "Rapport_${safeContName}_$timestamp.pdf"
            var pdfUri: Uri? = null

            val byteStream = java.io.ByteArrayOutputStream()
            document.writeTo(byteStream)
            val rawPdfBytes = byteStream.toByteArray()
            val finalPdfBytes = if (!jsonToParse.isNullOrBlank()) {
                val tag = "\n%###PRODSUIVI_DATA###$jsonToParse###END###\n"
                rawPdfBytes + tag.toByteArray(Charsets.UTF_8)
            } else {
                rawPdfBytes
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val contentValues = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                    put(MediaStore.MediaColumns.MIME_TYPE, "application/pdf")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                }
                pdfUri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, contentValues)
                if (pdfUri != null) {
                    contentResolver.openOutputStream(pdfUri)?.use { outputStream ->
                        outputStream.write(finalPdfBytes)
                    }
                }
            } else {
                val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                if (!downloadsDir.exists()) downloadsDir.mkdirs()
                val file = File(downloadsDir, displayName)
                FileOutputStream(file).use { outputStream ->
                    outputStream.write(finalPdfBytes)
                }
                pdfUri = FileProvider.getUriForFile(this, "${applicationContext.packageName}.fileprovider", file)
            }

            if (pdfUri != null) {
                Toast.makeText(this, "PDF enregistré dans Téléchargements", Toast.LENGTH_LONG).show()

                // Open with Intent.ACTION_VIEW + FLAG_GRANT_READ_URI_PERMISSION
                val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(pdfUri, "application/pdf")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                try {
                    startActivity(Intent.createChooser(viewIntent, "Ouvrir le Rapport PDF"))
                } catch (e: Exception) {
                    Log.w("MainActivity", "No app available to view PDF", e)
                }
            } else {
                throw IOException("Échec de création du fichier PDF dans le stockage")
            }
        } catch (e: Exception) {
            Log.e("MainActivity", "Erreur lors de la génération du PDF", e)
            Toast.makeText(this, "Erreur génération PDF : ${e.localizedMessage}", Toast.LENGTH_LONG).show()
        } finally {
            document.close()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handlePdfIntent(intent)
    }

    fun onWebViewPageFinished(view: WebView?) {
        deliverPendingImport()
    }

    private fun deliverPendingImport() {
        val json = pendingImportJson ?: return
        webView?.let { wv ->
            runOnUiThread {
                val escaped = JSONObject.quote(json)
                wv.evaluateJavascript("if (typeof window.importerConteneurPartenaire === 'function') { window.importerConteneurPartenaire($escaped); }", null)
                pendingImportJson = null
            }
        }
    }

    private fun handlePdfIntent(intent: Intent?) {
        if (intent == null) return
        val action = intent.action
        val uri = intent.data

        if (Intent.ACTION_VIEW == action && uri != null) {
            try {
                contentResolver.openInputStream(uri)?.use { inputStream ->
                    val bytes = inputStream.readBytes()
                    val text = String(bytes, Charsets.ISO_8859_1)
                    val startTag = "###PRODSUIVI_DATA###"
                    val endTag = "###END###"
                    val startIdx = text.indexOf(startTag)
                    if (startIdx != -1) {
                        val endIdx = text.indexOf(endTag, startIdx + startTag.length)
                        if (endIdx != -1) {
                            val rawJson = text.substring(startIdx + startTag.length, endIdx)
                            val utf8Json = String(rawJson.toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8)
                            pendingImportJson = utf8Json
                            deliverPendingImport()
                        } else {
                            Toast.makeText(this, "Données ProdSuivi incomplètes dans ce PDF", Toast.LENGTH_LONG).show()
                        }
                    } else {
                        Toast.makeText(this, "Ce PDF ne contient pas de sauvegarde ProdSuivi", Toast.LENGTH_LONG).show()
                    }
                }
            } catch (e: Exception) {
                Log.e("MainActivity", "Erreur lecture PDF importé", e)
                Toast.makeText(this, "Erreur lecture du fichier PDF", Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun saveAndSharePdf(base64Data: String?, fileName: String?, containerJson: String?) {
        try {
            val name = if (!fileName.isNullOrBlank()) fileName else "Rapport_ProdSuivi_${System.currentTimeMillis()}.pdf"
            val cacheFile = File(cacheDir, name)

            if (!base64Data.isNullOrBlank()) {
                val decodedBytes = android.util.Base64.decode(base64Data, android.util.Base64.DEFAULT)
                val textContent = String(decodedBytes, Charsets.ISO_8859_1)
                val finalBytes = if (!textContent.contains("###PRODSUIVI_DATA###") && !containerJson.isNullOrBlank()) {
                    val hiddenPayload = "\n%###PRODSUIVI_DATA###$containerJson###END###\n"
                    decodedBytes + hiddenPayload.toByteArray(Charsets.UTF_8)
                } else {
                    decodedBytes
                }
                FileOutputStream(cacheFile).use { it.write(finalBytes) }
            } else {
                generatePdf(containerJson)
                return
            }

            val uri = FileProvider.getUriForFile(this, "${applicationContext.packageName}.fileprovider", cacheFile)
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "application/pdf"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(shareIntent, "Partager le Rapport PDF"))
        } catch (e: Exception) {
            Log.e("MainActivity", "Erreur saveAndSharePdf", e)
            Toast.makeText(this, "Erreur partage PDF: ${e.localizedMessage}", Toast.LENGTH_SHORT).show()
        }
    }

    fun downloadJsPdfBase64(base64Data: String?, fileName: String?, containerJson: String?, openAfterSave: Boolean = false) {
        if (!containerJson.isNullOrBlank()) {
            lastContainerJson = containerJson
        }
        if (base64Data.isNullOrBlank()) {
            generatePdf(containerJson)
            return
        }
        try {
            val cleanBase64 = if (base64Data.contains(",")) base64Data.substringAfter(",") else base64Data
            val decodedBytes = android.util.Base64.decode(cleanBase64, android.util.Base64.DEFAULT)
            val textContent = String(decodedBytes, Charsets.ISO_8859_1)
            val finalBytes = if (!textContent.contains("###PRODSUIVI_DATA###") && !containerJson.isNullOrBlank()) {
                val hiddenPayload = "\n%###PRODSUIVI_DATA###$containerJson###END###\n"
                decodedBytes + hiddenPayload.toByteArray(Charsets.UTF_8)
            } else {
                decodedBytes
            }

            val rawName = if (!fileName.isNullOrBlank()) fileName else "Rapport-Conteneur-${System.currentTimeMillis()}.pdf"
            val displayName = if (rawName.endsWith(".pdf", ignoreCase = true)) rawName else "$rawName.pdf"
            var pdfUri: Uri? = null

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val contentValues = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                    put(MediaStore.MediaColumns.MIME_TYPE, "application/pdf")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                }
                pdfUri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, contentValues)
                if (pdfUri != null) {
                    contentResolver.openOutputStream(pdfUri)?.use { outputStream ->
                        outputStream.write(finalBytes)
                    }
                }
            } else {
                val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                if (!downloadsDir.exists()) downloadsDir.mkdirs()
                val file = File(downloadsDir, displayName)
                FileOutputStream(file).use { outputStream ->
                    outputStream.write(finalBytes)
                }
                pdfUri = FileProvider.getUriForFile(this, "${applicationContext.packageName}.fileprovider", file)
            }

            if (pdfUri != null) {
                Toast.makeText(this, "PDF généré avec succès", Toast.LENGTH_LONG).show()
                if (openAfterSave) {
                    val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(pdfUri, "application/pdf")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    try {
                        startActivity(Intent.createChooser(viewIntent, "Ouvrir le Rapport PDF"))
                    } catch (e: Exception) {
                        Log.w("MainActivity", "No app available to view PDF", e)
                    }
                }
            } else {
                throw IOException("Impossible d'enregistrer le fichier PDF dans Téléchargements")
            }
        } catch (e: Exception) {
            Log.e("MainActivity", "Erreur downloadJsPdfBase64", e)
            Toast.makeText(this, "Erreur PDF : ${e.localizedMessage}", Toast.LENGTH_LONG).show()
        }
    }

    fun openPdfBase64(base64Data: String?, fileName: String?, containerJson: String?) {
        if (base64Data.isNullOrBlank()) {
            generatePdf(containerJson)
            return
        }
        try {
            val cleanBase64 = if (base64Data.contains(",")) base64Data.substringAfter(",") else base64Data
            val decodedBytes = android.util.Base64.decode(cleanBase64, android.util.Base64.DEFAULT)
            val textContent = String(decodedBytes, Charsets.ISO_8859_1)
            val finalBytes = if (!textContent.contains("###PRODSUIVI_DATA###") && !containerJson.isNullOrBlank()) {
                val hiddenPayload = "\n%###PRODSUIVI_DATA###$containerJson###END###\n"
                decodedBytes + hiddenPayload.toByteArray(Charsets.UTF_8)
            } else {
                decodedBytes
            }
            val rawName = if (!fileName.isNullOrBlank()) fileName else "Rapport-Conteneur-${System.currentTimeMillis()}.pdf"
            val displayName = if (rawName.endsWith(".pdf", ignoreCase = true)) rawName else "$rawName.pdf"
            val cacheFile = File(cacheDir, displayName)
            FileOutputStream(cacheFile).use { it.write(finalBytes) }
            val uri = FileProvider.getUriForFile(this, "${applicationContext.packageName}.fileprovider", cacheFile)
            val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/pdf")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(Intent.createChooser(viewIntent, "Ouvrir le Rapport PDF"))
        } catch (e: Exception) {
            Log.e("MainActivity", "Erreur openPdfBase64", e)
            Toast.makeText(this, "Impossible d'ouvrir le PDF : ${e.localizedMessage}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun notifyBackupSaved(success: Boolean, fileName: String) {
        val escapedName = JSONObject.quote(fileName)
        webView?.post {
            webView?.evaluateJavascript(
                "if (typeof window.onBackupSavedToPhone === 'function') { window.onBackupSavedToPhone($success, $escapedName); }",
                null
            )
        }
    }

    fun syncLocalBackup(backupJson: String?) {
        val prefs = getSharedPreferences("prodsuivi_prefs", Context.MODE_PRIVATE)
        if (backupJson.isNullOrBlank()) {
            prefs.edit().remove("@auto_backup_json").apply()
        } else {
            prefs.edit().putString("@auto_backup_json", backupJson).apply()
        }
    }

    fun getLocalBackup(): String {
        val prefs = getSharedPreferences("prodsuivi_prefs", Context.MODE_PRIVATE)
        return prefs.getString("@auto_backup_json", "") ?: ""
    }

    fun saveBackupToPhone(backupJson: String?) {
        if (backupJson.isNullOrBlank()) {
            Toast.makeText(this, "Aucune donnée à sauvegarder", Toast.LENGTH_SHORT).show()
            return
        }
        syncLocalBackup(backupJson)
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val displayName = "ProdSuivi_Sauvegarde_$timestamp.json"
        pendingBackupFileName = displayName

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val contentValues = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                    put(MediaStore.MediaColumns.MIME_TYPE, "application/json")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                }
                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, contentValues)
                if (uri != null) {
                    contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(backupJson.toByteArray(Charsets.UTF_8))
                    }
                    Toast.makeText(this, "Sauvegarde enregistrée dans Téléchargements ($displayName)", Toast.LENGTH_LONG).show()
                    notifyBackupSaved(true, displayName)
                    return
                }
            } catch (e: Exception) {
                Log.w("MainActivity", "MediaStore backup fallback to SAF", e)
            }
        }

        // Fallback via Android file picker (zero storage permissions needed)
        pendingBackupJson = backupJson
        createBackupLauncher.launch(displayName)
    }

    fun chooseFolderAndSaveBackup(backupJson: String?) {
        if (backupJson.isNullOrBlank()) {
            Toast.makeText(this, "Aucune donnée à sauvegarder", Toast.LENGTH_SHORT).show()
            return
        }
        syncLocalBackup(backupJson)
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val displayName = "ProdSuivi_Sauvegarde_$timestamp.json"
        pendingBackupFileName = displayName
        pendingBackupJson = backupJson
        createBackupLauncher.launch(displayName)
    }

    fun shareBackupFile(backupJson: String?) {
        if (backupJson.isNullOrBlank()) return
        try {
            syncLocalBackup(backupJson)
            val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val fileName = "ProdSuivi_Sauvegarde_$timestamp.json"
            val cacheFile = File(cacheDir, fileName)
            FileOutputStream(cacheFile).use { it.write(backupJson.toByteArray(Charsets.UTF_8)) }

            val uri = FileProvider.getUriForFile(this, "${applicationContext.packageName}.fileprovider", cacheFile)
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "application/json"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "Sauvegarde ProdSuivi PRO V3")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(shareIntent, "Enregistrer ou partager la sauvegarde"))
            notifyBackupSaved(true, fileName)
        } catch (e: Exception) {
            Log.e("MainActivity", "Erreur partage sauvegarde", e)
            Toast.makeText(this, "Erreur partage sauvegarde : ${e.localizedMessage}", Toast.LENGTH_SHORT).show()
        }
    }

    fun saveBackupPdfToPhone(base64Data: String?, fileName: String?, payloadJson: String?) {
        if (base64Data.isNullOrBlank()) {
            Toast.makeText(this, "Erreur : PDF de sauvegarde vide", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            if (!payloadJson.isNullOrBlank()) {
                syncLocalBackup(payloadJson)
            }
            val decodedBytes = android.util.Base64.decode(base64Data, android.util.Base64.DEFAULT)
            val textContent = String(decodedBytes, Charsets.ISO_8859_1)
            val finalBytes = if (!textContent.contains("###PRODSUIVI_DATA###") && !payloadJson.isNullOrBlank()) {
                val hiddenPayload = "\n%###PRODSUIVI_DATA###$payloadJson###END###\n"
                decodedBytes + hiddenPayload.toByteArray(Charsets.UTF_8)
            } else {
                decodedBytes
            }

            val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val displayName = if (!fileName.isNullOrBlank()) fileName else "ProdSuivi_Sauvegarde_$timestamp.pdf"
            var pdfUri: Uri? = null

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val contentValues = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                    put(MediaStore.MediaColumns.MIME_TYPE, "application/pdf")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                }
                pdfUri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, contentValues)
                if (pdfUri != null) {
                    contentResolver.openOutputStream(pdfUri)?.use { out ->
                        out.write(finalBytes)
                    }
                }
            } else {
                val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                if (!downloadsDir.exists()) downloadsDir.mkdirs()
                val file = File(downloadsDir, displayName)
                FileOutputStream(file).use { out ->
                    out.write(finalBytes)
                }
                pdfUri = FileProvider.getUriForFile(this, "${applicationContext.packageName}.fileprovider", file)
            }

            if (pdfUri != null) {
                Toast.makeText(this, "PDF de sauvegarde enregistré dans Téléchargements ($displayName)", Toast.LENGTH_LONG).show()
                notifyBackupSaved(true, displayName)
            } else {
                Toast.makeText(this, "Impossible d'enregistrer le PDF de sauvegarde", Toast.LENGTH_LONG).show()
                notifyBackupSaved(false, displayName)
            }
        } catch (e: Exception) {
            Log.e("MainActivity", "Erreur saveBackupPdfToPhone", e)
            Toast.makeText(this, "Erreur sauvegarde PDF : ${e.localizedMessage}", Toast.LENGTH_LONG).show()
            notifyBackupSaved(false, fileName ?: "ProdSuivi_Sauvegarde.pdf")
        }
    }

    fun pickBackupFile() {
        try {
            openBackupLauncher.launch(arrayOf("application/pdf", "application/json", "text/plain", "*/*"))
        } catch (e: Exception) {
            Log.e("MainActivity", "Erreur ouverture sélecteur sauvegarde", e)
            Toast.makeText(this, "Impossible d'ouvrir le sélecteur de fichiers", Toast.LENGTH_SHORT).show()
        }
    }
}

class AndroidShare(private val activity: MainActivity) {
    @JavascriptInterface
    fun sharePDF(base64Data: String?, fileName: String?, containerJson: String?) {
        activity.runOnUiThread {
            activity.saveAndSharePdf(base64Data, fileName, containerJson)
        }
    }
}

class AndroidBridge(private val activity: MainActivity) {
    @JavascriptInterface
    fun isAppActivated(): Boolean {
        val prefs = activity.getSharedPreferences("prodsuivi_prefs", Context.MODE_PRIVATE)
        return prefs.getBoolean("@app_activee", false)
    }

    @JavascriptInterface
    fun setAppActivated(activated: Boolean) {
        val prefs = activity.getSharedPreferences("prodsuivi_prefs", Context.MODE_PRIVATE)
        prefs.edit().putBoolean("@app_activee", activated).apply()
    }

    @JavascriptInterface
    fun updateActiveContainer(containerJson: String?) {
        if (!containerJson.isNullOrBlank()) {
            activity.lastContainerJson = containerJson
        }
    }

    @JavascriptInterface
    fun generatePdf(containerJson: String?) {
        activity.runOnUiThread {
            activity.generatePdf(containerJson)
        }
    }

    @JavascriptInterface
    fun downloadJsPdfBase64(base64Data: String?, fileName: String?, containerJson: String?) {
        activity.runOnUiThread {
            activity.downloadJsPdfBase64(base64Data, fileName, containerJson, false)
        }
    }

    @JavascriptInterface
    fun openPdfBase64(base64Data: String?, fileName: String?, containerJson: String?) {
        activity.runOnUiThread {
            activity.openPdfBase64(base64Data, fileName, containerJson)
        }
    }

    @JavascriptInterface
    fun syncLocalBackup(backupJson: String?) {
        activity.syncLocalBackup(backupJson)
    }

    @JavascriptInterface
    fun getLocalBackup(): String {
        return activity.getLocalBackup()
    }

    @JavascriptInterface
    fun saveBackupToPhone(backupJson: String?) {
        activity.runOnUiThread {
            activity.saveBackupToPhone(backupJson)
        }
    }

    @JavascriptInterface
    fun chooseFolderAndSaveBackup(backupJson: String?) {
        activity.runOnUiThread {
            activity.chooseFolderAndSaveBackup(backupJson)
        }
    }

    @JavascriptInterface
    fun shareBackupFile(backupJson: String?) {
        activity.runOnUiThread {
            activity.shareBackupFile(backupJson)
        }
    }

    @JavascriptInterface
    fun pickBackupFile() {
        activity.runOnUiThread {
            activity.pickBackupFile()
        }
    }

    @JavascriptInterface
    fun saveBackupPdfToPhone(base64Data: String?, fileName: String?, payloadJson: String?) {
        activity.runOnUiThread {
            activity.saveBackupPdfToPhone(base64Data, fileName, payloadJson)
        }
    }

    @JavascriptInterface
    fun showToast(msg: String?) {
        activity.runOnUiThread {
            if (!msg.isNullOrBlank()) {
                Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun WebAppScreen(
    activity: MainActivity,
    modifier: Modifier = Modifier,
    onWebViewCreated: (WebView) -> Unit
) {
    AndroidView(
        modifier = modifier.fillMaxSize(),
        factory = { context ->
            WebView(context).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                // Use software layer type to avoid Mesa rendernode errors in emulators/cloud containers
                setLayerType(View.LAYER_TYPE_SOFTWARE, null)

                settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    databaseEnabled = true
                    allowFileAccess = true
                    allowContentAccess = true
                    useWideViewPort = true
                    loadWithOverviewMode = true
                    displayZoomControls = false
                    builtInZoomControls = false
                    cacheMode = WebSettings.LOAD_DEFAULT
                }

                // Bridges for native features and partner PDF sharing
                addJavascriptInterface(AndroidBridge(activity), "AndroidBridge")
                addJavascriptInterface(AndroidShare(activity), "AndroidShare")

                webChromeClient = WebChromeClient()
                webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        activity.onWebViewPageFinished(view)
                    }

                    override fun onRenderProcessGone(
                        view: WebView?,
                        detail: RenderProcessGoneDetail?
                    ): Boolean {
                        Log.w("MainActivity", "Renderer process exited gracefully (didCrash=${detail?.didCrash()})")
                        view?.let { wv ->
                            (wv.parent as? ViewGroup)?.removeView(wv)
                            wv.destroy()
                        }
                        return true
                    }

                    override fun shouldOverrideUrlLoading(
                        view: WebView?,
                        request: WebResourceRequest?
                    ): Boolean {
                        val url = request?.url?.toString() ?: return false
                        if (url.startsWith("file:///android_asset/")) {
                            return false
                        }
                        return try {
                            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
                            context.startActivity(intent)
                            true
                        } catch (e: Exception) {
                            false
                        }
                    }
                }

                setDownloadListener { url, _, contentDisposition, mimetype, _ ->
                    try {
                        if (url.startsWith("data:") && url.contains(";base64,")) {
                            val b64 = url.substringAfter(";base64,")
                            val guessedName = android.webkit.URLUtil.guessFileName(url, contentDisposition, mimetype)
                            activity.downloadJsPdfBase64(b64, guessedName, activity.lastContainerJson, false)
                        } else if (url.startsWith("blob:")) {
                            activity.generatePdf(activity.lastContainerJson)
                        } else {
                            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
                            context.startActivity(intent)
                        }
                    } catch (e: Exception) {
                        Log.e("WebView", "Download error", e)
                    }
                }

                val urlToLoad = try {
                    val publicList = context.assets.list("public")
                    if (publicList != null && publicList.contains("index.html")) {
                        "file:///android_asset/public/index.html"
                    } else {
                        "file:///android_asset/index.html"
                    }
                } catch (e: Exception) {
                    "file:///android_asset/index.html"
                }
                loadUrl(urlToLoad)
                onWebViewCreated(this)
            }
        }
    )
}
