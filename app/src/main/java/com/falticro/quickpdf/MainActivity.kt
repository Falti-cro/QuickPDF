package com.falticro.quickpdf

import android.Manifest
import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.text.DateFormat
import java.util.Date
import java.util.Locale

data class PdfDocument(
    val path: String,
    val name: String,
    val modified: Long,
    val size: Long,
    val folder: String
)

class PdfIndex(context: Context) : SQLiteOpenHelper(context, "quickpdf-index.db", null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE documents (uri TEXT PRIMARY KEY NOT NULL, name TEXT NOT NULL, modified INTEGER NOT NULL, size INTEGER NOT NULL, folder TEXT NOT NULL)")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    fun replaceAll(documents: List<PdfDocument>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("documents", null, null)
            documents.forEach { doc ->
                val values = ContentValues().apply {
                    put("uri", doc.path); put("name", doc.name); put("modified", doc.modified)
                    put("size", doc.size); put("folder", doc.folder)
                }
                db.insertWithOnConflict("documents", null, values, SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    fun all(): List<PdfDocument> {
        val result = mutableListOf<PdfDocument>()
        readableDatabase.query("documents", null, null, null, null, null, "modified DESC").use { c ->
            while (c.moveToNext()) result += PdfDocument(
                c.getString(c.getColumnIndexOrThrow("uri")),
                c.getString(c.getColumnIndexOrThrow("name")),
                c.getLong(c.getColumnIndexOrThrow("modified")),
                c.getLong(c.getColumnIndexOrThrow("size")),
                c.getString(c.getColumnIndexOrThrow("folder"))
            )
        }
        return result
    }
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme(colorScheme = lightColorScheme()) { QuickPdfApp() } }
    }
}

private fun hasStorageAccess(context: Context): Boolean =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        Environment.isExternalStorageManager()
    } else {
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE) ==
            PackageManager.PERMISSION_GRANTED
    }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun QuickPdfApp() {
    val context = androidx.compose.ui.platform.LocalContext.current
    val index = remember { PdfIndex(context.applicationContext) }
    var documents by remember { mutableStateOf(emptyList<PdfDocument>()) }
    var selectedTab by remember { mutableIntStateOf(0) }
    var scanning by remember { mutableStateOf(false) }
    var hasAccess by remember { mutableStateOf(hasStorageAccess(context)) }
    var status by remember { mutableStateOf("Scanning for PDF files…") }
    var refresh by remember { mutableIntStateOf(0) }

    suspend fun scanAllPdfs() {
        scanning = true
        status = "Scanning for PDF files…"
        val found = withContext(Dispatchers.IO) {
            val roots = linkedSetOf<File>()
            roots += Environment.getExternalStorageDirectory()
            context.getExternalFilesDirs(null).filterNotNull().forEach { appDir ->
                var root = appDir
                repeat(4) { root = root.parentFile ?: root }
                if (root.exists() && root.isDirectory) roots += root
            }

            val output = mutableListOf<PdfDocument>()
            val visited = hashSetOf<String>()

            fun isPdf(file: File): Boolean {
                if (!file.isFile || !file.name.endsWith(".pdf", ignoreCase = true)) return false
                return try {
                    RandomAccessFile(file, "r").use { raf ->
                        val bytes = ByteArray(minOf(1024L, raf.length()).toInt())
                        val count = raf.read(bytes)
                        count > 0 && String(bytes, 0, count, Charsets.ISO_8859_1).contains("%PDF-")
                    }
                } catch (_: Exception) { false }
            }

            fun walk(directory: File) {
                val canonical = try { directory.canonicalPath } catch (_: Exception) { return }
                if (!visited.add(canonical)) return
                val children = try { directory.listFiles() } catch (_: Exception) { null } ?: return
                for (child in children) {
                    if (child.isDirectory) {
                        if (directory.name.equals("Android", ignoreCase = true) &&
                            (child.name.equals("data", ignoreCase = true) ||
                             child.name.equals("obb", ignoreCase = true))) continue
                        walk(child)
                    } else if (isPdf(child)) {
                        output += PdfDocument(
                            child.absolutePath,
                            child.name,
                            child.lastModified(),
                            child.length(),
                            child.parentFile?.name ?: "Storage"
                        )
                    }
                }
            }

            roots.filter { it.exists() && it.isDirectory }.forEach { walk(it) }
            val sorted = output.distinctBy { it.path }.sortedByDescending { it.modified }
            index.replaceAll(sorted)
            sorted
        }
        documents = found
        status = if (found.isEmpty()) "No PDF files found." else "${found.size} PDFs"
        scanning = false
    }

    val settingsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { refresh++ }
    val legacyPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { refresh++ }

    LaunchedEffect(refresh) {
        hasAccess = hasStorageAccess(context)
        if (hasAccess) scanAllPdfs()
        else {
            documents = emptyList()
            status = "Allow storage access once so QuickPDF can find your PDFs automatically."
        }
    }

    val groups = remember(documents, selectedTab) {
        if (selectedTab == 0) documents.groupBy { it.folder.ifBlank { "Storage" } }.toSortedMap()
        else documents.groupBy {
            DateFormat.getDateInstance(DateFormat.LONG, Locale.getDefault()).format(Date(it.modified))
        }.toList().sortedByDescending { it.second.maxOfOrNull { doc -> doc.modified } ?: 0L }.toMap()
    }

    Scaffold(topBar = {
        TopAppBar(
            title = { Column {
                Text("QuickPDF", fontWeight = FontWeight.Bold)
                Text("PDF gallery.", style = MaterialTheme.typography.labelSmall)
            } },
            actions = {
                IconButton(onClick = { refresh++ }, enabled = hasAccess && !scanning) {
                    Text("↻", style = MaterialTheme.typography.headlineSmall)
                }
            }
        )
    }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            TabRow(selectedTabIndex = selectedTab) {
                Tab(selected = selectedTab == 0, onClick = { selectedTab = 0 }, text = { Text("Folders") })
                Tab(selected = selectedTab == 1, onClick = { selectedTab = 1 }, text = { Text("Timeline") })
            }
            if (!hasAccess) {
                Box(Modifier.fillMaxSize().padding(28.dp), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("Your PDFs, beautifully organized.", style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.height(8.dp))
                        Text(status, style = MaterialTheme.typography.bodyMedium)
                        Spacer(Modifier.height(18.dp))
                        Button(onClick = {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                                    data = Uri.parse("package:${context.packageName}")
                                }
                                try { settingsLauncher.launch(intent) }
                                catch (_: Exception) {
                                    settingsLauncher.launch(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                                }
                            } else {
                                legacyPermissionLauncher.launch(Manifest.permission.READ_EXTERNAL_STORAGE)
                            }
                        }) { Text("Grant storage access") }
                    }
                }
            } else if (documents.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(if (scanning) "Scanning PDFs…" else status,
                        style = MaterialTheme.typography.bodyMedium)
                }
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(minSize = 112.dp),
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(10.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    groups.forEach { (heading, docs) ->
                        item(span = { GridItemSpan(maxLineSpan) }) {
                            Text(heading, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 2.dp))
                        }
                        items(docs, key = { it.path }) { doc ->
                            PdfTile(doc) {
                                try {
                                    val file = File(doc.path)
                                    val contentUri = FileProvider.getUriForFile(
                                        context, "${context.packageName}.fileprovider", file
                                    )
                                    val intent = Intent(Intent.ACTION_VIEW).apply {
                                        setDataAndType(contentUri, "application/pdf")
                                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                    }
                                    context.startActivity(intent)
                                } catch (_: Exception) {
                                    status = "Couldn't open this PDF. Check that a PDF viewer is installed."
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PdfTile(document: PdfDocument, onClick: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var bitmap by remember(document.path, document.modified, document.size) { mutableStateOf<Bitmap?>(null) }
    var thumbnailFailed by remember(document.path, document.modified, document.size) { mutableStateOf(false) }
    LaunchedEffect(document.path, document.modified, document.size) {
        val result = withContext(Dispatchers.IO) { ThumbnailStore.loadOrCreate(context, document) }
        bitmap = result
        thumbnailFailed = result == null
    }
    Column(Modifier.fillMaxWidth().clickable(onClick = onClick), horizontalAlignment = Alignment.CenterHorizontally) {
        Surface(modifier = Modifier.fillMaxWidth().aspectRatio(3f / 4f),
            color = MaterialTheme.colorScheme.surfaceVariant,
            shape = MaterialTheme.shapes.small, shadowElevation = 1.dp) {
            when {
                bitmap != null -> Image(bitmap!!.asImageBitmap(), contentDescription = document.name,
                    contentScale = ContentScale.Fit)
                thumbnailFailed -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("Preview unavailable", color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.labelSmall)
                }
                else -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(document.name, style = MaterialTheme.typography.labelMedium, maxLines = 2,
            overflow = TextOverflow.Ellipsis, modifier = Modifier.fillMaxWidth())
    }
}

private object ThumbnailStore {
    private const val WIDTH = 360
    private const val HEIGHT = 480

    fun loadOrCreate(context: Context, document: PdfDocument): Bitmap? {
        val cacheDir = File(context.filesDir, "pdf-thumbnails").apply { mkdirs() }
        val source = "${document.path}|${document.modified}|${document.size}"
        val key = MessageDigest.getInstance("SHA-256").digest(source.toByteArray())
            .joinToString("") { "%02x".format(it) }
        val cacheFile = File(cacheDir, "$key.jpg")
        if (cacheFile.exists()) android.graphics.BitmapFactory.decodeFile(cacheFile.absolutePath)?.let { return it }

        return try {
            val pdfFile = File(document.path)
            ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY).use { descriptor ->
                PdfRenderer(descriptor).use { renderer ->
                    if (renderer.pageCount == 0) return null
                    renderer.openPage(0).use { page ->
                        val bitmap = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)
                        bitmap.eraseColor(Color.WHITE)
                        val scale = minOf(WIDTH.toFloat() / page.width, HEIGHT.toFloat() / page.height)
                        val matrix = Matrix().apply {
                            postScale(scale, scale)
                            postTranslate((WIDTH - page.width * scale) / 2f, (HEIGHT - page.height * scale) / 2f)
                        }
                        page.render(bitmap, null, matrix, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        FileOutputStream(cacheFile).use { out ->
                            bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out)
                        }
                        bitmap
                    }
                }
            }
        } catch (_: Exception) { null }
    }
}
