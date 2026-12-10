package com.falticro.quickpdf

import android.Manifest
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
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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

data class PdfDocument(
    val path: String,
    val name: String,
    val modified: Long,
    val size: Long
)

data class PdfFolder(
    val path: String,
    val name: String,
    val documents: List<PdfDocument>
)

class PdfIndex(context: Context) : SQLiteOpenHelper(context, "quickpdf-index.db", null, 2) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE documents (uri TEXT PRIMARY KEY NOT NULL, name TEXT NOT NULL, modified INTEGER NOT NULL, size INTEGER NOT NULL, folder TEXT NOT NULL)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("DROP TABLE IF EXISTS documents")
            onCreate(db)
        }
    }

    fun all(): List<PdfDocument> {
        val result = mutableListOf<PdfDocument>()
        readableDatabase.query("documents", arrayOf("uri", "name", "modified", "size"), null, null, null, null, "name COLLATE NOCASE ASC").use { c ->
            while (c.moveToNext()) result += PdfDocument(
                c.getString(0), c.getString(1), c.getLong(2), c.getLong(3)
            )
        }
        return result
    }

    // Keep unchanged rows. Replace only new or modified PDFs and remove paths no longer found.
    fun sync(documents: List<PdfDocument>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val existing = hashMapOf<String, Pair<Long, Long>>()
            db.query("documents", arrayOf("uri", "modified", "size"), null, null, null, null, null).use { c ->
                while (c.moveToNext()) existing[c.getString(0)] = c.getLong(1) to c.getLong(2)
            }
            val currentPaths = documents.mapTo(hashSetOf()) { it.path }
            existing.keys.filter { it !in currentPaths }.forEach { path ->
                db.delete("documents", "uri=?", arrayOf(path))
            }
            documents.forEach { doc ->
                if (existing[doc.path] != (doc.modified to doc.size)) {
                    val values = ContentValues().apply {
                        put("uri", doc.path)
                        put("name", doc.name)
                        put("modified", doc.modified)
                        put("size", doc.size)
                        put("folder", File(doc.path).parent ?: "")
                    }
                    db.insertWithOnConflict("documents", null, values, SQLiteDatabase.CONFLICT_REPLACE)
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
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
    var selectedFolder by remember { mutableStateOf<String?>(null) }
    var scanning by remember { mutableStateOf(false) }
    var hasAccess by remember { mutableStateOf(hasStorageAccess(context)) }
    var status by remember { mutableStateOf("Looking for PDF files…") }
    var refresh by remember { mutableIntStateOf(0) }

    suspend fun scanForChanges() {
        scanning = true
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
                            child.length()
                        )
                    }
                }
            }

            roots.filter { it.exists() && it.isDirectory }.forEach { walk(it) }
            val sorted = output.distinctBy { it.path }.sortedBy { it.name.lowercase() }
            index.sync(sorted)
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

    // Show the saved gallery immediately; the filesystem check runs afterwards in the background.
    LaunchedEffect(refresh) {
        hasAccess = hasStorageAccess(context)
        if (hasAccess) {
            documents = withContext(Dispatchers.IO) { index.all() }
            status = if (documents.isEmpty()) "Looking for PDF files…" else "${documents.size} PDFs"
            scanForChanges()
        } else {
            documents = emptyList()
            status = "Allow storage access once so QuickPDF can find your PDFs automatically."
        }
    }

    val folders = remember(documents) {
        documents.groupBy { File(it.path).parent ?: "" }
            .map { (path, docs) ->
                val folderFile = File(path)
                PdfFolder(path, folderFile.name.ifBlank { "Internal storage" }, docs.sortedBy { it.name.lowercase() })
            }
            .sortedBy { it.name.lowercase() + it.path.lowercase() }
    }
    val currentFolder = folders.firstOrNull { it.path == selectedFolder }

    Scaffold(topBar = {
        TopAppBar(
            title = {
                Column {
                    Text(currentFolder?.name ?: "QuickPDF", fontWeight = FontWeight.Bold)
                    Text(
                        if (currentFolder != null) "${currentFolder.documents.size} PDFs"
                        else if (scanning) "Checking for changes…" else status,
                        style = MaterialTheme.typography.labelSmall
                    )
                }
            },
            navigationIcon = {
                if (currentFolder != null) {
                    IconButton(onClick = { selectedFolder = null }) {
                        Text("‹", style = MaterialTheme.typography.headlineLarge)
                    }
                }
            },
            actions = {
                IconButton(onClick = { refresh++ }, enabled = hasAccess && !scanning) {
                    Text("↻", style = MaterialTheme.typography.headlineSmall)
                }
            }
        )
    }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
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
            } else if (currentFolder != null) {
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(minSize = 112.dp),
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(8.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    items(currentFolder.documents, key = { it.path }) { doc ->
                        PdfTile(doc) { openPdf(context, doc) }
                    }
                }
            } else if (folders.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(if (scanning) "Scanning PDFs…" else status)
                }
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(2),
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(4.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    items(folders, key = { it.path }) { folder ->
                        FolderTile(folder) { selectedFolder = folder.path }
                    }
                }
            }
        }
    }
}

private fun openPdf(context: Context, document: PdfDocument) {
    try {
        val file = File(document.path)
        val contentUri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(contentUri, "application/pdf")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(intent)
    } catch (_: Exception) {
        android.widget.Toast.makeText(context, "Couldn't open this PDF. Check that a PDF viewer is installed.", android.widget.Toast.LENGTH_LONG).show()
    }
}

@Composable
private fun FolderTile(folder: PdfFolder, onClick: () -> Unit) {
    Box(
        Modifier.fillMaxWidth().aspectRatio(0.92f).clip(RoundedCornerShape(2.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant).clickable(onClick = onClick)
    ) {
        PdfThumbnail(document = folder.documents.firstOrNull(), modifier = Modifier.fillMaxSize())
        Column(
            Modifier.align(Alignment.BottomStart).fillMaxWidth()
                .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.78f))
                .padding(horizontal = 7.dp, vertical = 5.dp)
        ) {
            Text(folder.name, color = MaterialTheme.colorScheme.primary,
                style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("${folder.documents.size} PDFs", color = MaterialTheme.colorScheme.primary,
                style = MaterialTheme.typography.labelMedium)
            val parentName = File(folder.path).parentFile?.name
            if (foldersHaveDuplicateName(folder.name, parentName)) {
                Text(folder.path, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

private fun foldersHaveDuplicateName(name: String, parentName: String?): Boolean = false

@Composable
private fun PdfTile(document: PdfDocument, onClick: () -> Unit) {
    Column(Modifier.fillMaxWidth().clickable(onClick = onClick), horizontalAlignment = Alignment.CenterHorizontally) {
        Surface(modifier = Modifier.fillMaxWidth().aspectRatio(3f / 4f),
            color = MaterialTheme.colorScheme.surfaceVariant,
            shape = MaterialTheme.shapes.extraSmall, shadowElevation = 1.dp) {
            PdfThumbnail(document, Modifier.fillMaxSize())
        }
        Spacer(Modifier.height(4.dp))
        Text(document.name, style = MaterialTheme.typography.labelMedium, maxLines = 2,
            overflow = TextOverflow.Ellipsis, modifier = Modifier.fillMaxWidth())
    }
}

@Composable
private fun PdfThumbnail(document: PdfDocument?, modifier: Modifier = Modifier) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var bitmap by remember(document?.path, document?.modified, document?.size) { mutableStateOf<Bitmap?>(null) }
    var failed by remember(document?.path, document?.modified, document?.size) { mutableStateOf(false) }
    LaunchedEffect(document?.path, document?.modified, document?.size) {
        if (document == null) return@LaunchedEffect
        val result = withContext(Dispatchers.IO) { ThumbnailStore.loadOrCreate(context, document) }
        bitmap = result
        failed = result == null
    }
    Box(modifier, contentAlignment = Alignment.Center) {
        when {
            bitmap != null -> Image(bitmap!!.asImageBitmap(), contentDescription = document?.name,
                modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            failed -> Text("Preview unavailable", color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.labelSmall)
            document != null -> CircularProgressIndicator()
        }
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
            ParcelFileDescriptor.open(File(document.path), ParcelFileDescriptor.MODE_READ_ONLY).use { descriptor ->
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
                        FileOutputStream(cacheFile).use { out -> bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out) }
                        bitmap
                    }
                }
            }
        } catch (_: Exception) { null }
    }
}
