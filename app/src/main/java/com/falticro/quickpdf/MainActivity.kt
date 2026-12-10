package com.falticro.quickpdf

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Bundle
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
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.text.DateFormat
import java.util.Date
import java.util.Locale

data class PdfDocument(
    val uri: String,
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
                    put("uri", doc.uri); put("name", doc.name); put("modified", doc.modified)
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun QuickPdfApp() {
    val context = androidx.compose.ui.platform.LocalContext.current
    val index = remember { PdfIndex(context.applicationContext) }
    val preferences = remember { context.getSharedPreferences("quickpdf", Context.MODE_PRIVATE) }
    var documents by remember { mutableStateOf(index.all()) }
    var selectedTab by remember { mutableIntStateOf(0) }
    var scanning by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("Choose a folder to start your PDF gallery.") }
    var treeUri by remember { mutableStateOf(preferences.getString("tree_uri", null)?.let(Uri::parse)) }

    suspend fun scan(uri: Uri) {
        scanning = true
        status = "Scanning PDFs…"
        val found = withContext(Dispatchers.IO) {
            val root = DocumentFile.fromTreeUri(context, uri)
            val output = mutableListOf<PdfDocument>()
            fun walk(folder: DocumentFile, relativePath: String) {
                folder.listFiles().forEach { file ->
                    if (file.isDirectory) {
                        val childName = file.name.orEmpty()
                        walk(file, if (relativePath.isEmpty()) childName else "$relativePath/$childName")
                    } else if (file.isFile && (file.name?.endsWith(".pdf", ignoreCase = true) == true ||
                                file.type.equals("application/pdf", ignoreCase = true))) {
                        output += PdfDocument(file.uri.toString(), file.name ?: "Untitled.pdf",
                            file.lastModified(), file.length(),
                            relativePath.ifEmpty { folder.name ?: "Selected folder" })
                    }
                }
            }
            if (root != null) walk(root, "")
            index.replaceAll(output)
            output.sortedByDescending { it.modified }
        }
        documents = found
        status = if (found.isEmpty()) "No PDF documents found in this folder." else "${found.size} PDFs"
        scanning = false
    }

    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            try {
                context.contentResolver.takePersistableUriPermission(uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            } catch (_: SecurityException) { }
            preferences.edit().putString("tree_uri", uri.toString()).apply()
            treeUri = uri
        }
    }

    LaunchedEffect(treeUri) { treeUri?.let { scan(it) } }

    val groups = remember(documents, selectedTab) {
        if (selectedTab == 0) documents.groupBy { it.folder.ifBlank { "Root" } }.toSortedMap()
        else documents.groupBy {
            DateFormat.getDateInstance(DateFormat.LONG, Locale.getDefault()).format(Date(it.modified))
        }.toList().sortedByDescending { it.second.maxOfOrNull { doc -> doc.modified } ?: 0L }.toMap()
    }

    Scaffold(topBar = {
        TopAppBar(
            title = { Column {
                Text("QuickPDF", fontWeight = FontWeight.Bold)
                Text("Gallery first.", style = MaterialTheme.typography.labelSmall)
            } },
            actions = { IconButton(onClick = { folderPicker.launch(treeUri) }) { Text("＋", style = MaterialTheme.typography.headlineSmall) } }
        )
    }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            TabRow(selectedTabIndex = selectedTab) {
                Tab(selected = selectedTab == 0, onClick = { selectedTab = 0 }, text = { Text("Folders") })
                Tab(selected = selectedTab == 1, onClick = { selectedTab = 1 }, text = { Text("Timeline") })
            }
            if (documents.isEmpty()) {
                Box(Modifier.fillMaxSize().padding(28.dp), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("Your PDFs, beautifully organized.", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.height(8.dp))
                        Text(status, style = MaterialTheme.typography.bodyMedium)
                        Spacer(Modifier.height(18.dp))
                        Surface(color = MaterialTheme.colorScheme.primary, shape = MaterialTheme.shapes.large,
                            modifier = Modifier.clickable { folderPicker.launch(treeUri) }) {
                            Text(if (scanning) "Scanning…" else "Choose PDF folder",
                                color = MaterialTheme.colorScheme.onPrimary,
                                modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp))
                        }
                    }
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
                        items(docs, key = { it.uri }) { doc ->
                            PdfTile(doc) {
                                try {
                                    val intent = Intent(Intent.ACTION_VIEW).apply {
                                        setDataAndType(Uri.parse(doc.uri), "application/pdf")
                                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                    }
                                    context.startActivity(intent)
                                } catch (_: Exception) { status = "No PDF viewer is available to open this document." }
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
    var bitmap by remember(document.uri, document.modified, document.size) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(document.uri, document.modified, document.size) {
        bitmap = withContext(Dispatchers.IO) { ThumbnailStore.loadOrCreate(context, document) }
    }
    Column(Modifier.fillMaxWidth().clickable(onClick = onClick), horizontalAlignment = Alignment.CenterHorizontally) {
        Surface(modifier = Modifier.fillMaxWidth().aspectRatio(3f / 4f), color = MaterialTheme.colorScheme.surfaceVariant,
            shape = MaterialTheme.shapes.small, shadowElevation = 1.dp) {
            if (bitmap != null) Image(bitmap!!.asImageBitmap(), contentDescription = document.name, contentScale = ContentScale.Fit)
            else Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("PDF", color = MaterialTheme.colorScheme.onSurfaceVariant, fontWeight = FontWeight.Bold)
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
        val source = "${document.uri}|${document.modified}|${document.size}"
        val key = MessageDigest.getInstance("SHA-256").digest(source.toByteArray())
            .joinToString("") { "%02x".format(it) }
        val cacheFile = File(cacheDir, "$key.jpg")
        if (cacheFile.exists()) android.graphics.BitmapFactory.decodeFile(cacheFile.absolutePath)?.let { return it }

        return try {
            val descriptor = context.contentResolver.openFileDescriptor(Uri.parse(document.uri), "r") ?: return null
            descriptor.use { pfd ->
                PdfRenderer(pfd).use { renderer ->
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
                        FileOutputStream(cacheFile).use { out -> bitmap.compress(Bitmap.CompressFormat.JPEG, 86, out) }
                        bitmap
                    }
                }
            }
        } catch (_: Exception) { null }
    }
}
