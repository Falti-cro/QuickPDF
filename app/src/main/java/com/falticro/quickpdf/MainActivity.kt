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
import androidx.activity.compose.BackHandler
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.launch
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.security.MessageDigest

data class PdfDocument(val path: String, val name: String, val modified: Long, val size: Long)
data class PdfFolder(val path: String, val name: String, val documents: List<PdfDocument>)

class PdfIndex(context: Context) : SQLiteOpenHelper(context, "quickpdf-index.db", null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE documents (uri TEXT PRIMARY KEY NOT NULL, name TEXT NOT NULL, modified INTEGER NOT NULL, size INTEGER NOT NULL, folder TEXT NOT NULL)")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {}
    fun all(): List<PdfDocument> {
        val result = mutableListOf<PdfDocument>()
        readableDatabase.query("documents", arrayOf("uri","name","modified","size"), null,null,null,null,"name COLLATE NOCASE ASC").use { c ->
            while (c.moveToNext()) result += PdfDocument(c.getString(0),c.getString(1),c.getLong(2),c.getLong(3))
        }
        return result
    }
    fun sync(documents: List<PdfDocument>) {
        val db=writableDatabase; db.beginTransaction()
        try {
            val existing=hashMapOf<String,Triple<Long,Long,String>>()
            db.query("documents",arrayOf("uri","modified","size","name"),null,null,null,null,null).use { c ->
                while(c.moveToNext()) existing[c.getString(0)]=Triple(c.getLong(1),c.getLong(2),c.getString(3))
            }
            val paths=documents.mapTo(hashSetOf()){it.path}
            existing.keys.filter{it !in paths}.forEach{db.delete("documents","uri=?",arrayOf(it))}
            documents.forEach { d ->
                if(existing[d.path] != Triple(d.modified,d.size,d.name)) {
                    val v=ContentValues().apply { put("uri",d.path);put("name",d.name);put("modified",d.modified);put("size",d.size);put("folder",File(d.path).parent ?: "") }
                    db.insertWithOnConflict("documents",null,v,SQLiteDatabase.CONFLICT_REPLACE)
                }
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }
    fun applyFileChanges(removedPaths: Set<String>, addedOrUpdated: List<PdfDocument>) {
        val db=writableDatabase
        db.beginTransaction()
        try {
            removedPaths.forEach { db.delete("documents","uri=?",arrayOf(it)) }
            addedOrUpdated.forEach { d ->
                val values=ContentValues().apply {
                    put("uri",d.path); put("name",d.name); put("modified",d.modified)
                    put("size",d.size); put("folder",File(d.path).parent ?: "")
                }
                db.insertWithOnConflict("documents",null,values,SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) { super.onCreate(savedInstanceState); setContent { MaterialTheme(colorScheme=lightColorScheme()) { QuickPdfApp() } } }
}

private fun hasStorageAccess(c: Context): Boolean =
    if(Build.VERSION.SDK_INT>=Build.VERSION_CODES.R) Environment.isExternalStorageManager()
    else ContextCompat.checkSelfPermission(c,Manifest.permission.READ_EXTERNAL_STORAGE)==PackageManager.PERMISSION_GRANTED

private enum class SortMode { NAME, DATE, SIZE, COUNT, RECENT }
private enum class DialogMode { NONE, RENAME, DELETE, DETAILS, DESTINATION, SETTINGS }

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
private fun QuickPdfApp() {
    val context=androidx.compose.ui.platform.LocalContext.current
    val index= remember { PdfIndex(context.applicationContext) }
    var docs by remember { mutableStateOf(emptyList<PdfDocument>()) }
    var selectedFolder by remember { mutableStateOf<String?>(null) }
    var selected by remember { mutableStateOf(setOf<String>()) }
    var scanning by remember { mutableStateOf(false) }
    var access by remember { mutableStateOf(hasStorageAccess(context)) }
    var status by remember { mutableStateOf("Looking for PDF files…") }
    var refresh by remember { mutableIntStateOf(0) }
    var menu by remember { mutableStateOf(false) }
    var sortMenu by remember { mutableStateOf(false) }
    var showHidden by remember { mutableStateOf(false) }
    var folderSort by remember { mutableStateOf(SortMode.NAME) }
    var pdfSort by remember { mutableStateOf(SortMode.NAME) }
    var folderDescending by remember { mutableStateOf(false) }
    var pdfDescending by remember { mutableStateOf(false) }
    var directories by remember { mutableStateOf(emptyList<String>()) }
    var operationRunning by remember { mutableStateOf(false) }
    val scope= rememberCoroutineScope()
    var dialog by remember { mutableStateOf(DialogMode.NONE) }
    var target by remember { mutableStateOf<PdfDocument?>(null) }
    var renameText by remember { mutableStateOf("") }
    var destination by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf("") }
    var viewerStartIndex by remember { mutableIntStateOf(-1) }

    BackHandler(enabled=!operationRunning && (dialog!=DialogMode.NONE || sortMenu || menu || selected.isNotEmpty() || selectedFolder!=null)) {
        when {
            dialog!=DialogMode.NONE -> dialog=DialogMode.NONE
            sortMenu -> sortMenu=false
            menu -> menu=false
            selected.isNotEmpty() -> selected= emptySet()
            selectedFolder!=null -> selectedFolder=null
        }
    }

    suspend fun scan() {
        scanning=true
        try {
            val found=withContext(Dispatchers.IO) {
                val roots=linkedSetOf<File>(); roots += Environment.getExternalStorageDirectory()
                context.getExternalFilesDirs(null).filterNotNull().forEach { f ->
                    var root=f; repeat(4){root=root.parentFile ?: root}; if(root.exists() && root.isDirectory) roots+=root
                }
                val out=mutableListOf<PdfDocument>()
                val dirs=linkedSetOf<String>()
                val visited=hashSetOf<String>()
                var complete=true
                fun validPdf(f:File):Boolean {
                    if(!f.isFile || !f.name.endsWith(".pdf",true)) return false
                    return try { RandomAccessFile(f,"r").use { r -> val b=ByteArray(minOf(1024L,r.length()).toInt()); val n=r.read(b); n>0 && String(b,0,n,Charsets.ISO_8859_1).contains("%PDF-") } } catch(_:Exception){complete=false;false}
                }
                fun walk(dir:File) {
                    val canonical=try{dir.canonicalPath}catch(_:Exception){complete=false;return}
                    if(!visited.add(canonical))return
                    dirs+=canonical
                    val children=try{dir.listFiles()}catch(_:Exception){null}
                    if(children==null){complete=false;return}
                    children.forEach { f ->
                        if(f.isDirectory) {
                            if(dir.name.equals("Android",true) && (f.name.equals("data",true)||f.name.equals("obb",true))) return@forEach
                            walk(f)
                        } else if(validPdf(f)) out+=PdfDocument(f.absolutePath,f.name,f.lastModified(),f.length())
                    }
                }
                roots.filter{it.exists()&&it.isDirectory}.forEach{walk(it)}
                val sorted=out.distinctBy{it.path}.sortedBy{it.name.lowercase()}
                val visible=if(complete){index.sync(sorted);ThumbnailStore.prune(context,sorted);sorted}else(index.all()+sorted).distinctBy{it.path}
                Triple(visible,dirs.sorted(),complete)
            }
            docs=found.first
            directories=found.second
            status=if(found.first.isEmpty()) "No PDF files found." else "${found.first.size} PDFs"
            if(!found.third) status += " • Some locations could not be scanned"
        } catch(e:Exception) {
            status="Scan failed: ${e.message ?: "storage error"}"
        } finally {
            scanning=false
        }
    }

    val settingsLauncher=rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()){refresh++}
    val permissionLauncher=rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()){refresh++}
    LaunchedEffect(refresh) {
        access=hasStorageAccess(context)
        if(access) { docs=withContext(Dispatchers.IO){index.all()}; status=if(docs.isEmpty())"Looking for PDF files…" else "${docs.size} PDFs"; scan() }
        else { docs= emptyList(); directories=emptyList(); status="Allow storage access so QuickPDF can find your PDFs automatically." }
    }
    val activity=context as? ComponentActivity
    DisposableEffect(activity) {
        var firstResume=activity?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED)!=true
        val observer=LifecycleEventObserver { _,event ->
            if(event==Lifecycle.Event.ON_RESUME) {
                if(firstResume) firstResume=false else refresh++
            }
        }
        activity?.lifecycle?.addObserver(observer)
        onDispose { activity?.lifecycle?.removeObserver(observer) }
    }
    LaunchedEffect(docs) { selected=selected.intersect(docs.map{it.path}.toSet()) }
    LaunchedEffect(docs,selectedFolder) {
        if(selectedFolder!=null && docs.none{File(it.path).parent==selectedFolder}) selectedFolder=null
    }

    val folders=remember(docs,showHidden,folderSort,folderDescending) {
        val list=docs.filter { showHidden || it.path.split(File.separatorChar).none { segment -> segment.startsWith(".") } }
            .groupBy{File(it.path).parent ?: ""}
            .map{(p,files)->PdfFolder(p,File(p).name.ifBlank{"Internal storage"},files)}
        val sorted=when(folderSort){
            SortMode.COUNT->list.sortedBy{it.documents.size}
            SortMode.RECENT->list.sortedBy{it.documents.maxOfOrNull{d->d.modified} ?: 0L}
            else->list.sortedWith(compareBy<PdfFolder> { it.name.lowercase() }.thenBy { it.path })
        }
        if(folderDescending)sorted.reversed() else sorted
    }
    val folder=folders.firstOrNull{it.path==selectedFolder}
    val visibleDocs=remember(folder,pdfSort,pdfDescending) {
        val list=folder?.documents.orEmpty()
        val sorted=when(pdfSort){
            SortMode.DATE->list.sortedBy{it.modified}
            SortMode.SIZE->list.sortedBy{it.size}
            else->list.sortedWith(compareBy<PdfDocument> { it.name.lowercase() })
        }
        if(pdfDescending)sorted.reversed() else sorted
    }
    val selectedDocs=docs.filter{it.path in selected}
    fun startRename(d:PdfDocument){target=d;renameText=d.name;dialog=DialogMode.RENAME}
    fun share(items:List<PdfDocument>) {
        try {
            val uris=ArrayList(items.map{FileProvider.getUriForFile(context,"${context.packageName}.fileprovider",File(it.path))})
            val i=Intent(Intent.ACTION_SEND_MULTIPLE).apply{type="application/pdf";putParcelableArrayListExtra(Intent.EXTRA_STREAM,uris);addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)}
            context.startActivity(Intent.createChooser(i,"Share PDFs"))
        }catch(_:Exception){message="Unable to share the selected PDFs."}
    }
    fun performFileAction(action:String, items:List<PdfDocument>, dest:String?=null) {
        if(operationRunning || items.isEmpty()) return
        operationRunning=true
        val renameValue=renameText.trim()
        scope.launch {
            val outcome=withContext(Dispatchers.IO) {
                val failed=mutableListOf<String>()
                val failedPaths=mutableSetOf<String>()
                val removedPaths=mutableSetOf<String>()
                val addedOrUpdated=mutableListOf<PdfDocument>()
                var completed=0
                items.forEach { d ->
                    val src=File(d.path)
                    val ok=try {
                        when(action) {
                            "delete" -> src.isFile && src.delete() && !src.exists()
                            "rename" -> {
                                val safeName=if(renameValue.endsWith(".pdf",true)) renameValue else "$renameValue.pdf"
                                val to=File(src.parentFile,safeName)
                                if(safeName.isBlank() || !src.isFile || src.parentFile?.isDirectory!=true) false
                                else if(to.canonicalFile==src.canonicalFile) false
                                else if(to.exists()) false
                                else { java.nio.file.Files.move(src.toPath(),to.toPath()); to.isFile && !src.exists() }
                            }
                            "copy" -> {
                                val dir=dest?.let(::File)
                                val to=dir?.let{File(it,src.name)}
                                if(!src.isFile || dir?.isDirectory!=true || to==null || to.exists() || to.canonicalFile==src.canonicalFile) false
                                else {
                                    val temp=File(dir,".${src.name}.${System.nanoTime()}.quickpdf-tmp")
                                    try {
                                        src.copyTo(temp,overwrite=false)
                                        val valid=temp.isFile && temp.length()==src.length()
                                        val committed=valid && temp.renameTo(to)
                                        if(!committed) temp.delete()
                                        committed && to.isFile && to.length()==src.length()
                                    } catch(_:Exception) { temp.delete(); false }
                                }
                            }
                            "move" -> {
                                val dir=dest?.let(::File)
                                val to=dir?.let{File(it,src.name)}
                                if(!src.isFile || dir?.isDirectory!=true || to==null || to.exists() || to.canonicalFile==src.canonicalFile) false
                                else {
                                    val direct=try { java.nio.file.Files.move(src.toPath(),to.toPath()); true } catch(_:Exception) { false }
                                    if(direct) !src.exists() && to.isFile
                                    else {
                                        val temp=File(dir,".${src.name}.${System.nanoTime()}.quickpdf-tmp")
                                        try {
                                            src.copyTo(temp,overwrite=false)
                                            val valid=temp.isFile && temp.length()==src.length()
                                            val committed=valid && temp.renameTo(to)
                                            if(!committed) temp.delete()
                                            if(committed && to.isFile && to.length()==src.length()) {
                                                if(src.delete()) true else { to.delete(); false }
                                            } else { to.delete(); false }
                                        } catch(_:Exception) { temp.delete(); to.delete(); false }
                                    }
                                }
                            }
                            else -> false
                        }
                    } catch(_:Exception) { false }
                    if(ok) {
                        completed++
                        when(action) {
                            "delete", "move", "rename" -> removedPaths += d.path
                        }
                        val resultingFile = when(action) {
                            "copy" -> dest?.let { File(it,src.name) }
                            "move" -> dest?.let { File(it,src.name) }
                            "rename" -> File(src.parentFile, if(renameValue.endsWith(".pdf",true)) renameValue else "$renameValue.pdf")
                            else -> null
                        }
                        resultingFile?.takeIf { it.isFile }?.let {
                            addedOrUpdated += PdfDocument(it.absolutePath,it.name,it.lastModified(),it.length())
                        }
                    } else { failed+=d.name; failedPaths+=d.path }
                }
                index.applyFileChanges(removedPaths,addedOrUpdated)
                Triple(completed,failed,failedPaths)
            }
            selected=if(action=="copy") selected else outcome.third
            dialog=DialogMode.NONE
            val actionName=when(action){"delete"->"deleted";"move"->"moved";"copy"->"copied";"rename"->"renamed";else->"processed"}
            message=if(outcome.second.isEmpty()) "${outcome.first} PDF(s) $actionName successfully."
                else "${outcome.first} PDF(s) $actionName. Failed: "+outcome.second.joinToString(", ")
            operationRunning=false
            refresh++
        }
    }

    Scaffold(topBar={
        TopAppBar(
            title={Column{Text(if(selected.isNotEmpty())"${selected.size} selected" else folder?.name ?: "QuickPDF",fontWeight=FontWeight.Bold);Text(if(folder!=null)"${folder.documents.size} PDFs" else if(scanning)"Checking for changes…" else status,style=MaterialTheme.typography.labelSmall)}},
            navigationIcon={if(folder!=null || selected.isNotEmpty()) IconButton(onClick={if(selected.isNotEmpty())selected= emptySet() else selectedFolder=null}){Text("‹",style=MaterialTheme.typography.headlineLarge)}},
            actions={
                if(selected.isNotEmpty()) {
                    TextButton(onClick={selected=visibleDocs.map{it.path}.toSet()}){Text("Select all")}
                    TextButton(onClick={share(selectedDocs)}){Text("Share")}
                    Box { TextButton(onClick={menu=true}){Text("⋮")}; DropdownMenu(expanded=menu,onDismissRequest={menu=false}) {
                        DropdownMenuItem(text={Text("Move to")},onClick={menu=false;dialog=DialogMode.DESTINATION;destination=null;message="move"})
                        DropdownMenuItem(text={Text("Copy to")},onClick={menu=false;dialog=DialogMode.DESTINATION;destination=null;message="copy"})
                        DropdownMenuItem(text={Text("Rename")},onClick={menu=false;if(selectedDocs.size==1)startRename(selectedDocs.first()) else message="Rename one PDF at a time."})
                        DropdownMenuItem(text={Text("Details")},onClick={menu=false;if(selectedDocs.size==1){target=selectedDocs.first();dialog=DialogMode.DETAILS}else message="Select one PDF to view details."})
                        DropdownMenuItem(text={Text("Delete")},onClick={menu=false;dialog=DialogMode.DELETE})
                    }}
                } else {
                    IconButton(onClick={refresh++},enabled=access&&!scanning){Text("↻",style=MaterialTheme.typography.headlineSmall)}
                    Box { TextButton(onClick={menu=true}){Text("⋮")}; DropdownMenu(expanded=menu,onDismissRequest={menu=false}) {
                        if(folder==null) {
                            DropdownMenuItem(text={Text("Sort")},onClick={menu=false;sortMenu=true})
                            DropdownMenuItem(text={Text(if(showHidden)"Hide hidden" else "Show hidden")},onClick={menu=false;showHidden=!showHidden})
                            DropdownMenuItem(text={Text("Settings")},onClick={menu=false;dialog=DialogMode.SETTINGS})
                        } else {
                            DropdownMenuItem(text={Text("Sort")},onClick={menu=false;sortMenu=true})
                            DropdownMenuItem(text={Text("Select all")},onClick={menu=false;selected=visibleDocs.map{it.path}.toSet()})
                            DropdownMenuItem(text={Text("Settings")},onClick={menu=false;dialog=DialogMode.SETTINGS})
                        }
                    }}
                }
            }
        )
    }) { pad ->
        Column(Modifier.fillMaxSize().padding(pad)) {
            if(!access) Box(Modifier.fillMaxSize().padding(24.dp),contentAlignment=Alignment.Center){Column(horizontalAlignment=Alignment.CenterHorizontally){Text(status);Spacer(Modifier.height(16.dp));Button(onClick={
                if(Build.VERSION.SDK_INT>=Build.VERSION_CODES.R){val i=Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply{data=Uri.parse("package:${context.packageName}")};try{settingsLauncher.launch(i)}catch(_:Exception){settingsLauncher.launch(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))}}
                else permissionLauncher.launch(Manifest.permission.READ_EXTERNAL_STORAGE)
            }){Text("Grant storage access")}}}
            else if(folder!=null) LazyVerticalGrid(columns=GridCells.Fixed(3),modifier=Modifier.fillMaxSize(),contentPadding=PaddingValues(4.dp),horizontalArrangement=Arrangement.spacedBy(3.dp),verticalArrangement=Arrangement.spacedBy(5.dp)) {
                items(visibleDocs,key={it.path}){d->PdfTile(d,d.path in selected,{if(selected.isNotEmpty())selected=if(d.path in selected)selected-d.path else selected+d.path else viewerStartIndex=visibleDocs.indexOfFirst{it.path==d.path}},{if(d.path in selected)selected=selected-d.path else selected=selected+d.path})}
            }
            else if(folders.isEmpty()) Box(Modifier.fillMaxSize(),contentAlignment=Alignment.Center){Text(if(scanning)"Scanning PDFs…" else status)}
            else LazyVerticalGrid(columns=GridCells.Fixed(2),modifier=Modifier.fillMaxSize(),contentPadding=PaddingValues(4.dp),horizontalArrangement=Arrangement.spacedBy(4.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
                items(folders,key={it.path}){f->FolderTile(f){selectedFolder=f.path}}
            }
        }
    }

    if(viewerStartIndex>=0) PdfViewerDialog(documents=visibleDocs,initialIndex=viewerStartIndex,onDismiss={viewerStartIndex=-1})

    if(sortMenu) AlertDialog(onDismissRequest={sortMenu=false},title={Text("Sort by")},text={Column{
        val options=if(folder==null)listOf("Name" to SortMode.NAME,"PDF count" to SortMode.COUNT,"Most recently modified" to SortMode.RECENT) else listOf("Name" to SortMode.NAME,"Date modified" to SortMode.DATE,"File size" to SortMode.SIZE)
        options.forEach{(label,mode)->TextButton(onClick={if(folder==null)folderSort=mode else pdfSort=mode;sortMenu=false}){Text(label)}}
        val isDescending=if(folder==null)folderDescending else pdfDescending
        TextButton(onClick={if(folder==null)folderDescending=!folderDescending else pdfDescending=!pdfDescending}){Text(if(isDescending)"Descending ↓" else "Ascending ↑")}
    }},confirmButton={TextButton(onClick={sortMenu=false}){Text("Close")}})
    when(dialog){
        DialogMode.RENAME->AlertDialog(onDismissRequest={if(!operationRunning)dialog=DialogMode.NONE},title={Text("Rename PDF")},text={OutlinedTextField(renameText,{renameText=it},singleLine=true,enabled=!operationRunning)},confirmButton={TextButton(enabled=renameText.isNotBlank()&&!operationRunning,onClick={target?.let{performFileAction("rename",listOf(it))} ?: run{message="No PDF selected."}}){Text(if(operationRunning)"Working…" else "Rename")}},dismissButton={TextButton(enabled=!operationRunning,onClick={dialog=DialogMode.NONE}){Text("Cancel")}})
        DialogMode.DELETE->AlertDialog(onDismissRequest={if(!operationRunning)dialog=DialogMode.NONE},title={Text("Delete PDFs?")},text={Text("Delete ${selectedDocs.size} selected PDF(s)? This cannot be undone.")},confirmButton={TextButton(enabled=!operationRunning,onClick={performFileAction("delete",selectedDocs)}){Text(if(operationRunning)"Working…" else "Delete")}},dismissButton={TextButton(enabled=!operationRunning,onClick={dialog=DialogMode.NONE}){Text("Cancel")}})
        DialogMode.DESTINATION->AlertDialog(onDismissRequest={if(!operationRunning)dialog=DialogMode.NONE},title={Text(if(message=="move")"Move to" else "Copy to")},text={LazyColumn(modifier=Modifier.heightIn(max=420.dp)){items(directories){path->TextButton(onClick={destination=path},enabled=!operationRunning){val label=File(path).name.ifBlank{"Internal storage"};Text((if(destination==path)"✓ " else "")+label)}}}},confirmButton={TextButton(enabled=destination!=null&&!operationRunning,onClick={performFileAction(message,selectedDocs,destination)}){Text(if(operationRunning)"Working…" else "Continue")}},dismissButton={TextButton(enabled=!operationRunning,onClick={dialog=DialogMode.NONE}){Text("Cancel")}})
        DialogMode.DETAILS->AlertDialog(onDismissRequest={dialog=DialogMode.NONE},title={Text("Details")},text={Text(target?.let{"${it.name}\n${it.size/1024} KB\n${it.path}"} ?: "")},confirmButton={TextButton(onClick={dialog=DialogMode.NONE}){Text("Close")}})
        DialogMode.SETTINGS->AlertDialog(onDismissRequest={dialog=DialogMode.NONE},title={Text("QuickPDF settings")},text={Column{Text("Version 0.6.0");Text("PDF files are indexed locally on this device.");Text("Hidden folders are ${if(showHidden)"shown" else "hidden"}.")}},confirmButton={TextButton(onClick={dialog=DialogMode.NONE}){Text("Close")}},dismissButton={TextButton(onClick={dialog=DialogMode.NONE;refresh++}){Text("Rescan")}})
        DialogMode.NONE->Unit
    }
    if(message.isNotBlank() && dialog==DialogMode.NONE) {
        AlertDialog(
            onDismissRequest={message=""},
            title={Text("Operation result")},
            text={Text(message)},
            confirmButton={TextButton(onClick={message=""}){Text("OK")}}
        )
    }
}


@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PdfViewerDialog(documents:List<PdfDocument>,initialIndex:Int,onDismiss:()->Unit) {
    var documentIndex by remember(documents,initialIndex) { mutableIntStateOf(initialIndex.coerceIn(0,(documents.size-1).coerceAtLeast(0))) }
    val document=documents.getOrNull(documentIndex) ?: return
    var pageCount by remember(document.path) { mutableIntStateOf(0) }
    var currentPage by remember(document.path) { mutableIntStateOf(0) }
    var zoom by remember(document.path) { mutableFloatStateOf(1f) }
    var pan by remember(document.path) { mutableStateOf(Offset.Zero) }
    var showDetails by remember(document.path) { mutableStateOf(false) }
    val listState=rememberLazyListState()

    LaunchedEffect(document.path) {
        pageCount=withContext(Dispatchers.IO) { readPdfPageCount(document.path) }
        currentPage=0
        zoom=1f
        pan=Offset.Zero
        listState.scrollToItem(0)
    }
    LaunchedEffect(listState,pageCount) {
        snapshotFlow { listState.firstVisibleItemIndex }.collect { currentPage=it }
    }
    val transformState=rememberTransformableState { zoomChange, panChange, _ ->
        val next=(zoom*zoomChange).coerceIn(1f,5f)
        zoom=next
        pan=if(next>1.01f) pan+panChange else Offset.Zero
    }
    var horizontalDrag by remember { mutableFloatStateOf(0f) }

    Dialog(onDismissRequest=onDismiss,properties=DialogProperties(usePlatformDefaultWidth=false)) {
        Surface(modifier=Modifier.fillMaxSize(),color=MaterialTheme.colorScheme.surface) {
            Column(Modifier.fillMaxSize()) {
                Row(Modifier.fillMaxWidth().height(56.dp).background(MaterialTheme.colorScheme.surfaceVariant).padding(horizontal=8.dp),verticalAlignment=Alignment.CenterVertically) {
                    TextButton(onClick=onDismiss) { Text("Close") }
                    Text(document.name,modifier=Modifier.weight(1f),maxLines=1,overflow=TextOverflow.Ellipsis,fontWeight=FontWeight.Medium)
                    Text(if(pageCount>0) "${(currentPage+1).coerceAtMost(pageCount)}/$pageCount" else "PDF",style=MaterialTheme.typography.labelMedium)
                }
                Box(
                    Modifier.weight(1f).fillMaxWidth().background(ComposeColor(0xFF333333))
                        .pointerInput(documentIndex,zoom,documents.size) {
                            if(zoom<=1.01f) {
                                detectHorizontalDragGestures(
                                    onDragStart={horizontalDrag=0f},
                                    onHorizontalDrag={change,amount->horizontalDrag+=amount;change.consume()},
                                    onDragEnd={
                                        if(horizontalDrag < -90f && documentIndex<documents.lastIndex) documentIndex++
                                        else if(horizontalDrag > 90f && documentIndex>0) documentIndex--
                                        horizontalDrag=0f
                                    },
                                    onDragCancel={horizontalDrag=0f}
                                )
                            }
                        }
                ) {
                    if(pageCount>0) {
                        LazyColumn(
                            state=listState,
                            modifier=Modifier.fillMaxSize()
                                .transformable(state=transformState,canPan={zoom>1.01f})
                                .graphicsLayer {
                                    scaleX=zoom
                                    scaleY=zoom
                                    translationX=pan.x
                                    translationY=pan.y
                                },
                            contentPadding=PaddingValues(vertical=10.dp),
                            verticalArrangement=Arrangement.spacedBy(10.dp)
                        ) {
                            items(pageCount,key={ "${document.path}:$it" }) { page ->
                                PdfPageView(document.path,page,onLongPress={showDetails=true},onDoubleTap={zoom=if(zoom>1.01f)1f else 2f;pan=Offset.Zero})
                            }
                        }
                    } else {
                        Box(Modifier.fillMaxSize(),contentAlignment=Alignment.Center) {
                            if(pageCount==0) CircularProgressIndicator()
                        }
                    }
                    if(documents.size>1) {
                        Row(Modifier.align(Alignment.BottomCenter).padding(10.dp).clip(RoundedCornerShape(24.dp)).background(MaterialTheme.colorScheme.surface.copy(alpha=.92f)).padding(horizontal=8.dp,vertical=2.dp),verticalAlignment=Alignment.CenterVertically) {
                            TextButton(onClick={if(documentIndex>0)documentIndex--},enabled=documentIndex>0) { Text("‹ Previous") }
                            Text("${documentIndex+1} / ${documents.size}",style=MaterialTheme.typography.labelMedium)
                            TextButton(onClick={if(documentIndex<documents.lastIndex)documentIndex++},enabled=documentIndex<documents.lastIndex) { Text("Next ›") }
                        }
                    }
                }
                Row(Modifier.fillMaxWidth().height(42.dp).background(MaterialTheme.colorScheme.surfaceVariant),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.Center) {
                    Text("Pinch or double-tap to zoom • Swipe left/right for next PDF",style=MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
    if(showDetails) {
        val sizeText=when {
            document.size >= 1024L*1024L -> String.format(java.util.Locale.getDefault(),"%.2f MB",document.size/(1024f*1024f))
            else -> String.format(java.util.Locale.getDefault(),"%.1f KB",document.size/1024f)
        }
        val modifiedText=java.text.DateFormat.getDateTimeInstance().format(java.util.Date(document.modified))
        AlertDialog(
            onDismissRequest={showDetails=false},
            title={Text("PDF details")},
            text={Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
                Text(document.name,fontWeight=FontWeight.SemiBold)
                Text("Size: $sizeText")
                Text("Last modified: $modifiedText")
                Text("Location",style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.primary)
                Text(document.path,style=MaterialTheme.typography.bodySmall)
            }},
            confirmButton={TextButton(onClick={showDetails=false}){Text("Close")}}
        )
    }
}

@Composable
private fun PdfPageView(path:String,pageIndex:Int,onLongPress:()->Unit,onDoubleTap:()->Unit) {
    var bitmap by remember(path,pageIndex) { mutableStateOf<Bitmap?>(null) }
    var failed by remember(path,pageIndex) { mutableStateOf(false) }
    LaunchedEffect(path,pageIndex) {
        val result=withContext(Dispatchers.IO) { renderPdfPage(path,pageIndex) }
        bitmap=result
        failed=result==null
    }
    Box(Modifier.fillMaxWidth().padding(horizontal=8.dp).clip(RoundedCornerShape(2.dp)).background(ComposeColor.White).pointerInput(path,pageIndex) { detectTapGestures(onLongPress={onLongPress()},onDoubleTap={onDoubleTap()}) },contentAlignment=Alignment.Center) {
        when {
            bitmap!=null -> Image(bitmap!!.asImageBitmap(),contentDescription="PDF page ${pageIndex+1}",modifier=Modifier.fillMaxWidth().aspectRatio(bitmap!!.width.toFloat()/bitmap!!.height.toFloat()),contentScale=ContentScale.Fit)
            failed -> Text("This page could not be rendered.",modifier=Modifier.padding(24.dp),color=ComposeColor.DarkGray)
            else -> Box(Modifier.height(220.dp),contentAlignment=Alignment.Center) { CircularProgressIndicator() }
        }
    }
}

private fun readPdfPageCount(path:String):Int = try {
    ParcelFileDescriptor.open(File(path),ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
        PdfRenderer(fd).use { it.pageCount }
    }
} catch(_:Exception) { 0 }

private fun renderPdfPage(path:String,pageIndex:Int):Bitmap? = try {
    ParcelFileDescriptor.open(File(path),ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
        PdfRenderer(fd).use { renderer ->
            if(pageIndex !in 0 until renderer.pageCount) return null
            renderer.openPage(pageIndex).use { page ->
                val maxWidth=1440f
                val maxHeight=2200f
                val scale=minOf(maxWidth/page.width.toFloat(),maxHeight/page.height.toFloat())
                val width=(page.width*scale).toInt().coerceAtLeast(1)
                val height=(page.height*scale).toInt().coerceAtLeast(1)
                Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888).also { bitmap ->
                    bitmap.eraseColor(android.graphics.Color.WHITE)
                    page.render(bitmap,null,null,PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                }
            }
        }
    }
} catch(_:Exception) { null }

private fun openPdf(context:Context,d:PdfDocument) {
    try { val uri=FileProvider.getUriForFile(context,"${context.packageName}.fileprovider",File(d.path));context.startActivity(Intent(Intent.ACTION_VIEW).apply{setDataAndType(uri,"application/pdf");addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)}) }
    catch(_:Exception){android.widget.Toast.makeText(context,"Couldn't open this PDF. Check that a PDF viewer is installed.",android.widget.Toast.LENGTH_LONG).show()}
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FolderTile(folder:PdfFolder,onClick:()->Unit) {
    Box(Modifier.fillMaxWidth().aspectRatio(.92f).clip(RoundedCornerShape(2.dp)).background(MaterialTheme.colorScheme.surfaceVariant).combinedClickable(onClick=onClick)) {
        PdfThumbnail(folder.documents.minByOrNull{it.name.lowercase()},Modifier.fillMaxSize())
        Column(Modifier.align(Alignment.BottomStart).fillMaxWidth().background(MaterialTheme.colorScheme.surface.copy(alpha=.78f)).padding(horizontal=7.dp,vertical=5.dp)) {
            Text(folder.name,color=MaterialTheme.colorScheme.primary,style=MaterialTheme.typography.titleMedium,maxLines=1,overflow=TextOverflow.Ellipsis)
            Text("${folder.documents.size}",color=MaterialTheme.colorScheme.primary,style=MaterialTheme.typography.labelMedium)
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PdfTile(document:PdfDocument,selected:Boolean,onClick:()->Unit,onLongClick:()->Unit) {
    Column(Modifier.fillMaxWidth().combinedClickable(onClick=onClick,onLongClick=onLongClick),horizontalAlignment=Alignment.CenterHorizontally) {
        Box(Modifier.fillMaxWidth().aspectRatio(3f/4f).clip(RoundedCornerShape(2.dp)).background(MaterialTheme.colorScheme.surfaceVariant)) {
            PdfThumbnail(document,Modifier.fillMaxSize())
            if(selected) Box(Modifier.align(Alignment.TopEnd).padding(5.dp).size(25.dp).clip(RoundedCornerShape(50)).background(MaterialTheme.colorScheme.primary),contentAlignment=Alignment.Center){Text("✓",color=MaterialTheme.colorScheme.onPrimary,fontWeight=FontWeight.Bold)}
        }
        Spacer(Modifier.height(3.dp))
        Text(document.name,style=MaterialTheme.typography.labelSmall,maxLines=2,overflow=TextOverflow.Ellipsis,modifier=Modifier.fillMaxWidth())
    }
}

@Composable
private fun PdfThumbnail(document:PdfDocument?,modifier:Modifier=Modifier) {
    val context=androidx.compose.ui.platform.LocalContext.current
    var bitmap by remember(document?.path,document?.modified,document?.size){mutableStateOf<Bitmap?>(null)}
    LaunchedEffect(document?.path,document?.modified,document?.size) {
        if(document!=null) bitmap=withContext(Dispatchers.IO){ThumbnailStore.loadOrCreate(context,document)}
    }
    Box(modifier,contentAlignment=Alignment.Center) {
        if(bitmap!=null) Image(bitmap!!.asImageBitmap(),contentDescription=document?.name,modifier=Modifier.fillMaxSize(),contentScale=ContentScale.Crop)
        else if(document!=null) CircularProgressIndicator()
    }
}

private object ThumbnailStore {
    private const val W=360; private const val H=480
    fun prune(context:Context,documents:List<PdfDocument>) {
        val dir=File(context.filesDir,"pdf-thumbnails")
        if(!dir.isDirectory) return
        val keep=documents.mapTo(hashSetOf()){key(it)+".jpg"}
        dir.listFiles()?.forEach { if(it.isFile && it.name !in keep) it.delete() }
    }
    private fun key(d:PdfDocument):String =
        MessageDigest.getInstance("SHA-256").digest("${d.path}|${d.modified}|${d.size}".toByteArray()).joinToString(""){"%02x".format(it)}
    fun loadOrCreate(context:Context,d:PdfDocument):Bitmap? {
        val dir=File(context.filesDir,"pdf-thumbnails").apply{mkdirs()}
        val file=File(dir,"${key(d)}.jpg")
        if(file.exists()) android.graphics.BitmapFactory.decodeFile(file.absolutePath)?.let{return it}
        return try {
            ParcelFileDescriptor.open(File(d.path),ParcelFileDescriptor.MODE_READ_ONLY).use{fd->PdfRenderer(fd).use{renderer->
                if(renderer.pageCount==0)return null
                renderer.openPage(0).use{page->
                    val bmp=Bitmap.createBitmap(W,H,Bitmap.Config.ARGB_8888);bmp.eraseColor(Color.WHITE)
                    val scale=minOf(W.toFloat()/page.width,H.toFloat()/page.height)
                    val matrix=Matrix().apply{postScale(scale,scale);postTranslate((W-page.width*scale)/2f,(H-page.height*scale)/2f)}
                    page.render(bmp,null,matrix,PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    FileOutputStream(file).use{bmp.compress(Bitmap.CompressFormat.JPEG,90,it)};bmp
                }
            }}
        }catch(_:Exception){null}
    }
}
