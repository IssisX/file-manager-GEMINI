package com.issisx.filemanager

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.graphics.ImageDecoder
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.provider.DocumentsContract
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.text.textembedder.TextEmbedder
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit

class Index(private val context: Context) : SQLiteOpenHelper(context, "intelligence.db", null, 1) {
    private val resolver = context.contentResolver
    private val modelFile = File(context.filesDir, "encoder.tflite")
    private var encoder: TextEmbedder? = null
    private var identity = ""
    private val ocrDelegate = lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }
    private val ocr by ocrDelegate
    override fun onConfigure(db: SQLiteDatabase) { db.setForeignKeyConstraintsEnabled(true) }
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE files(root TEXT NOT NULL,id TEXT NOT NULL,name TEXT NOT NULL,path TEXT NOT NULL,mime TEXT NOT NULL,size INTEGER NOT NULL,modified INTEGER NOT NULL,state TEXT NOT NULL,detail TEXT NOT NULL,model TEXT NOT NULL,PRIMARY KEY(root,id))")
        db.execSQL("CREATE TABLE chunks(root TEXT NOT NULL,id TEXT NOT NULL,part TEXT NOT NULL,body TEXT NOT NULL,vector BLOB,FOREIGN KEY(root,id) REFERENCES files(root,id) ON DELETE CASCADE)")
        db.execSQL("CREATE INDEX chunks_file ON chunks(root,id)")
    }
    override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) { error("No migration for this prototype") }
    private fun loadModel(file: File): TextEmbedder {
        val buffer = RandomAccessFile(file, "r").use { it.channel.map(FileChannel.MapMode.READ_ONLY,0,it.length()) }
        return TextEmbedder.createFromOptions(context, TextEmbedder.TextEmbedderOptions.builder()
            .setBaseOptions(BaseOptions.builder().setModelAssetBuffer(buffer).build()).setQuantize(false).build())
    }
    private fun vector(model: TextEmbedder, text: String): FloatArray {
        val v = model.embed(text).embeddingResult().embeddings().first().floatEmbedding()
        require(v.isNotEmpty() && v.all { it.isFinite() } && v.any { it != 0f }) { "Invalid model output" }
        return v
    }
    fun modelStatus(): String {
        if (encoder == null && modelFile.isFile) {
            val model = loadModel(modelFile)
            try {
                vector(model, "File intelligence")
                identity = hash(modelFile)
                encoder = model
            } catch (e: Exception) { model.close(); throw e }
        }
        return if (encoder == null) "Local encoder initializes on first index" else "Neural model: " + identity.take(12)
    }
    private fun hash(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(65536)
            while (true) { val n = input.read(buf); if (n < 0) break; digest.update(buf,0,n) }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
    // Provision the pinned public encoder on first indexing, not through a file picker.
    fun ensureModel():String {
        if(modelFile.isFile) return modelStatus()
        val connection=java.net.URL("https://storage.googleapis.com/mediapipe-models/text_embedder/universal_sentence_encoder/float32/1/universal_sentence_encoder.tflite").openConnection() as javax.net.ssl.HttpsURLConnection
        try {
            connection.instanceFollowRedirects=false
            connection.connectTimeout=15000; connection.readTimeout=30000
            require(connection.responseCode==200) { "Encoder download HTTP "+connection.responseCode }
            return connection.inputStream.use { installModel(it) }
        } finally { connection.disconnect() }
    }
    private fun installModel(inputStream:java.io.InputStream): String {
        val temp = File(context.filesDir, "encoder-import.tmp")
        try {
            inputStream.use { input ->
                temp.outputStream().use { out ->
                    val buffer = ByteArray(65536); var total = 0L
                    while (true) {
                        checkActive()
                        val n = input.read(buffer); if (n < 0) break
                        total += n; require(total <= 32L*1024*1024) { "Encoder exceeds 32 MiB" }
                        out.write(buffer,0,n)
                    }
                }
            }
            val newIdentity = hash(temp)
            val candidate = loadModel(temp)
            try {
                val a = vector(candidate,"A dog is running through a park")
                val b = vector(candidate,"A puppy races across a grassy field")
                val c = vector(candidate,"Database schema migration and SQL transactions")
                val related = Retrieval.cosine(a,b); val unrelated = Retrieval.cosine(a,c)
                require(related > unrelated) { "Model semantic smoke check failed" }
                checkActive()
                check(temp.renameTo(modelFile)) { "Could not install model" }
                encoder?.close()
                encoder = candidate; identity = newIdentity
                return "Local encoder ready; related %.3f > unrelated %.3f.".format(Locale.US,related,unrelated)
            } catch (e: Exception) { candidate.close(); throw e }
        } finally { temp.delete() }
    }
    private fun checkActive() { if (Thread.currentThread().isInterrupted) throw InterruptedException("Cancelled") }
    private data class Entry(val id:String,val uri:Uri,val name:String,val path:String,val mime:String,val size:Long,val modified:Long)
    private fun permitted(tree: Uri) {
        require(resolver.persistedUriPermissions.any { it.uri == tree && it.isReadPermission }) { "Folder permission unavailable; select the folder again" }
    }
    private fun entries(tree: Uri): List<Entry> {
        val out = mutableListOf<Entry>()
        val pending = ArrayDeque<Pair<String,String>>()
        val visited = mutableSetOf<String>()
        pending.add(DocumentsContract.getTreeDocumentId(tree) to "")
        val columns = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED)
        while (pending.isNotEmpty()) {
            checkActive()
            val (id,path) = pending.removeFirst()
            if (!visited.add(id)) continue
            require(visited.size <= 2000 && out.size <= 2000) { "Prototype scope limit: choose a smaller folder" }
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree,id)
            val cursor = resolver.query(children,columns,null,null,null) ?: error("Could not enumerate folder")
            cursor.use {
                while (it.moveToNext()) {
                    checkActive()
                    val childId = it.getString(0) ?: error("Missing document ID")
                    val name = it.getString(1) ?: childId
                    val mime = it.getString(2) ?: "application/octet-stream"
                    val relative = if (path.isEmpty()) name else "$path/$name"
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) pending.add(childId to relative)
                    else out.add(Entry(childId,DocumentsContract.buildDocumentUriUsingTree(tree,childId),name,relative,mime,if(it.isNull(3)) -1 else it.getLong(3),if(it.isNull(4)) 0 else it.getLong(4)))
                    require(out.size+pending.size <= 2000) { "Prototype scope limit: choose a smaller folder" }
                }
                require(!it.extras.getBoolean(DocumentsContract.EXTRA_LOADING,false)) { "Provider is still loading; rescan later" }
                require(it.extras.getString(DocumentsContract.EXTRA_ERROR).isNullOrBlank()) { "Provider reported an enumeration error" }
            }
        }
        return out.distinctBy { it.id }
    }
    private fun extract(entry: Entry): List<Pair<String,Content.Extracted>> {
        val ext = entry.name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        fun one(result:Content.Extracted) = listOf("body" to result)
        return when {
            ext == "docx" || entry.mime == "application/vnd.openxmlformats-officedocument.wordprocessingml.document" ->
                one(resolver.openInputStream(entry.uri)!!.use(Content::docx))
            ext == "pdf" || entry.mime == "application/pdf" -> {
                val descriptor = resolver.openFileDescriptor(entry.uri,"r") ?: error("Cannot open PDF")
                val renderer = try { PdfRenderer(descriptor) } catch(e:Exception) { descriptor.close(); throw e }
                renderer.use { pdf ->
                    val pages = mutableListOf<Pair<String,Content.Extracted>>()
                    var remaining = Content.MAX_CHARS
                    for (i in 0 until minOf(pdf.pageCount,100)) {
                        checkActive()
                        if (remaining <= 0) break
                        val text = pdf.openPage(i).use { page -> page.textContents.joinToString("\n") { it.text } }
                        val capped = text.take(remaining)
                        pages.add("page "+(i+1) to Content.finish(capped,text.length>remaining))
                        remaining -= capped.length
                    }
                    if (pages.size < pdf.pageCount) pages.add("limit" to Content.Extracted("","partial"))
                    pages.ifEmpty { listOf("body" to Content.Extracted("","empty")) }
                }
            }
            entry.mime.startsWith("image/") -> {
                val source = ImageDecoder.createSource(resolver,entry.uri)
                val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    val longest = maxOf(info.size.width,info.size.height)
                    if (longest > 2048) decoder.setTargetSampleSize((longest+2047)/2048)
                }
                try {
                    val result = Tasks.await(ocr.process(InputImage.fromBitmap(bitmap,0)),45,TimeUnit.SECONDS)
                    one(Content.finish(result.text))
                } finally { bitmap.recycle() }
            }
            entry.mime.startsWith("text/") || ext in setOf("txt","md","kt","kts","java","py","js","ts","tsx","jsx","json","xml","html","css","csv","yaml","yml","toml","ini","gradle","sh","c","cpp","h","rs","go","sql","log") ->
                one(resolver.openInputStream(entry.uri)!!.use(Content::text))
            else -> one(Content.Extracted("","unsupported"))
        }
    }
    fun localExcerpt(file:java.io.File):String {
        require(file.isFile)
        val mime=android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase(Locale.ROOT)) ?: "application/octet-stream"
        return extract(Entry(file.absolutePath,Uri.fromFile(file),file.name,file.name,mime,file.length(),file.lastModified())).joinToString("\n") { it.second.text }.take(600)
    }
    data class Stats(val files:Int,val chunks:Int,val embedded:Int,val states:String)
    fun stats(tree:Uri): Stats {
        permitted(tree)
        return statsRoot(tree.toString())
    }
    private fun statsRoot(root:String):Stats {
        val db=readableDatabase
        val states=mutableListOf<String>(); var files=0
        db.rawQuery("SELECT state,count(*) FROM files WHERE root=? GROUP BY state",arrayOf(root)).use {
            while(it.moveToNext()) { files+=it.getInt(1); states.add(it.getString(0)+": "+it.getInt(1)) }
        }
        db.rawQuery("SELECT count(*),count(CASE WHEN chunks.vector IS NOT NULL AND files.model=? THEN 1 END) FROM chunks JOIN files USING(root,id) WHERE chunks.root=?",arrayOf(identity,root)).use {
            it.moveToFirst(); return Stats(files,it.getInt(0),it.getInt(1),states.joinToString(" · "))
        }
    }
    private fun prepareEncoder(progress:(String)->Unit):String {
        return try {
            progress("Preparing local semantic search")
            ensureModel()
        } catch(e:InterruptedException) { throw e }
        catch(e:Exception) {
            checkActive()
            "Local encoder unavailable: "+(e.message ?: e.javaClass.simpleName)+"; keyword indexing only"
        }
    }
    fun scan(tree:Uri, force:Boolean, progress:(String)->Unit):String {
        permitted(tree)
        val model=prepareEncoder(progress)
        val started=System.nanoTime()
        val files=entries(tree)
        return scanEntries(tree.toString(),files,force,progress,{permitted(tree)},started,System.nanoTime()-started,Int.MAX_VALUE,false,true)+"\n"+model
    }
    private fun sharedRoot(snapshot:Recovery.Snapshot)="shared:"+snapshot.root.absolutePath
    private fun sharedPermission() {
        require(android.os.Environment.isExternalStorageManager()) { "All-files permission unavailable" }
    }
    fun sharedStats(snapshot:Recovery.Snapshot):Stats {
        sharedPermission()
        return statsRoot(sharedRoot(snapshot))
    }
    private fun localEntry(item:Recovery.Item):Entry {
        val file=item.file
        val ext=file.extension.lowercase(Locale.ROOT)
        val mime=android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
        return Entry(item.path,Uri.fromFile(file),file.name,item.path,mime,item.bytes,item.modified)
    }
    fun scanShared(snapshot:Recovery.Snapshot,onEmbedding:()->Unit={},progress:(String)->Unit):String {
        sharedPermission()
        val model=prepareEncoder(progress)
        val started=System.nanoTime()
        val files=snapshot.items.sortedWith(compareByDescending<Recovery.Item> {
            val ext=it.file.extension.lowercase(Locale.ROOT)
            ext in setOf("pdf","docx","txt","md","kt","java","py","js","ts","json","xml","csv","jpg","jpeg","png","webp")
        }.thenByDescending { it.bytes }).map(::localEntry)
        return scanEntries(sharedRoot(snapshot),files,false,progress,{sharedPermission()},started,System.nanoTime()-started,250,true,false,onEmbedding)+"\n"+model
    }
    private fun scanEntries(root:String,files:List<Entry>,force:Boolean,progress:(String)->Unit,access:()->Unit,
        started:Long,discoveryNs:Long,budget:Int,shared:Boolean,reconcile:Boolean,onEmbedding:()->Unit={}):String {
        val db=writableDatabase
        var extractNs=0L; var embeddingNs=0L; var embeddingFailures=0
        val existing=mutableSetOf<String>()
        var reused=0; var processed=0
        var limited=false
        var reportedEmbedding=false
        for ((i,entry) in files.withIndex()) {
            checkActive(); existing.add(entry.id)
            val unchanged = !force && entry.modified>0 && entry.size>=0 && db.rawQuery(
                "SELECT 1 FROM files WHERE root=? AND id=? AND size=? AND modified=? AND path=? AND mime=? AND model=? AND "+(if(shared) "1=1" else "state NOT IN ('error','partial','embedding_error')"),
                arrayOf(root,entry.id,entry.size.toString(),entry.modified.toString(),entry.path,entry.mime,identity)).use { it.moveToFirst() }
            if(unchanged) { reused++; continue }
            if(processed>=budget) { limited=true; break }
            if(shared) {
                val f=File(entry.uri.path ?: error("Missing local path"))
                if(!f.isFile || f.length()!=entry.size || f.lastModified()!=entry.modified) continue
            }
            progress("Index "+(processed+1)+"/"+minOf(budget,files.size)+" · "+entry.path)
            var state:String; var detail=""
            val chunks=mutableListOf<Triple<String,String,ByteArray?>>()
            try {
                val extractionStarted=System.nanoTime()
                val parts=try { extract(entry) } finally { extractNs+=System.nanoTime()-extractionStarted }
                state=when {
                    parts.any{it.second.state=="partial"} -> "partial"
                    parts.any{it.second.state=="indexed"} -> "indexed"
                    else -> parts.first().second.state
                }
                var embeddingFailed=false
                for((label,extracted) in parts) for(part in Content.chunks(extracted.text)) {
                    checkActive()
                    val begin=System.nanoTime()
                    val vec=try {
                        if(embeddingFailed) null else encoder?.let { Retrieval.pack(vector(it,part.text)) }
                    } catch(e:Exception) {
                        if(e is InterruptedException || Thread.currentThread().isInterrupted) throw InterruptedException("Cancelled")
                        embeddingFailed=true
                        detail="Extraction: "+state+"; embedding: "+(e.message ?: e.javaClass.simpleName).take(350)
                        null
                    } finally { embeddingNs+=System.nanoTime()-begin }
                    if(vec!=null&&!reportedEmbedding){reportedEmbedding=true;onEmbedding()}
                    chunks.add(Triple(label+" · char "+part.offset,part.text,vec))
                }
                if(embeddingFailed) { state="embedding_error"; embeddingFailures++ }
            } catch(e:InterruptedException) { throw e }
            catch(e:SecurityException) { throw e }
            catch(e:Exception) { state="error"; detail=e.message?.take(400) ?: e.javaClass.simpleName; chunks.clear() }
            checkActive()
            if(shared) {
                val f=File(entry.uri.path ?: error("Missing local path"))
                if(!f.isFile || f.length()!=entry.size || f.lastModified()!=entry.modified) continue
            }
            db.beginTransaction()
            try {
                db.delete("files","root=? AND id=?",arrayOf(root,entry.id))
                db.insertOrThrow("files",null,ContentValues().apply {
                    put("root",root); put("id",entry.id); put("name",entry.name); put("path",entry.path); put("mime",entry.mime)
                    put("size",entry.size); put("modified",entry.modified); put("state",state); put("detail",detail); put("model",identity)
                })
                for((part,body,vec) in chunks) db.insertOrThrow("chunks",null,ContentValues().apply {
                    put("root",root); put("id",entry.id); put("part",part); put("body",body)
                    if(vec!=null) put("vector",vec)
                })
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
            processed++
        }
        checkActive(); access()
        val obsolete=mutableListOf<String>()
        if(reconcile && !limited) db.rawQuery("SELECT id FROM files WHERE root=?",arrayOf(root)).use { while(it.moveToNext()) if(it.getString(0) !in existing) obsolete.add(it.getString(0)) }
        db.beginTransaction()
        try {
            obsolete.forEach { db.delete("files","root=? AND id=?",arrayOf(root,it)) }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        return "Processed $processed · reused $reused · removed "+obsolete.size+" stale entries\n"+
            "Scan "+(System.nanoTime()-started)/1_000_000+" ms · discovery "+discoveryNs/1_000_000+
            " ms · extraction "+extractNs/1_000_000+" ms · embedding "+embeddingNs/1_000_000+
            " ms · embedding failures "+embeddingFailures+(if(limited) "\nBatch limit reached; index next batch to continue." else "")
    }
    fun search(tree:Uri,query:String,semantic:Boolean,semanticOnly:Boolean=false):List<Retrieval.Hit> {
        permitted(tree)
        return searchRoot(tree.toString(),query,semantic,semanticOnly,20) { _,_,_->true }.also { permitted(tree) }
    }
    fun sharedSearch(snapshot:Recovery.Snapshot,query:String,limit:Int=60):Pair<List<Retrieval.Hit>,String> {
        sharedPermission()
        val current=snapshot.items.associateBy { it.path }
        val status=try { modelStatus() } catch(e:Exception) { "Local encoder unavailable; keyword only" }
        val hits=searchRoot(sharedRoot(snapshot),query,encoder!=null,false,limit) { id,size,modified ->
            val item=current[id]
            item!=null && item.bytes==size && item.modified==modified && Recovery.unchanged(item)
        }
        sharedPermission()
        return hits to status
    }
    /** Search persisted shared content without requiring a fresh whole-device census. */
    fun sharedSearch(root:File,query:String,limit:Int=80,scope:Recovery.SearchScope=Recovery.SearchScope()):Pair<List<Retrieval.Hit>,String> {
        sharedPermission()
        val base=root.canonicalFile
        val status=try { modelStatus() } catch(e:Exception) { "Local encoder unavailable; keyword only" }
        val checked=mutableMapOf<String,Boolean>()
        val hits=searchRoot("shared:"+base.absolutePath,query,encoder!=null,false,limit) { id,size,modified ->
            scope.includes(id) && checked.getOrPut(id) {
                val file=File(base,id)
                Recovery.unchanged(Recovery.Item(file,id,size,modified))
            }
        }
        sharedPermission()
        return hits to status
    }
    private fun searchRoot(root:String,query:String,semantic:Boolean,semanticOnly:Boolean,limit:Int,
        valid:(String,Long,Long)->Boolean):List<Retrieval.Hit> {
        if(semantic) modelStatus()
        val q=Retrieval.tokens(query)
        val v=if(semantic) vector(encoder ?: error("Index files to initialize the local encoder"),query) else null
        // Retain the strongest lexical and semantic evidence per file, bounding heap use.
        val lexical=mutableMapOf<String,Retrieval.Hit>()
        val neural=mutableMapOf<String,Retrieval.Hit>()
        readableDatabase.rawQuery("SELECT f.id,f.name,f.path,f.model,c.part,c.body,c.vector,f.size,f.modified FROM files f LEFT JOIN chunks c ON f.root=c.root AND f.id=c.id WHERE f.root=?",arrayOf(root)).use {
            while(it.moveToNext()) {
                checkActive()
                if(!valid(it.getString(0),it.getLong(7),it.getLong(8))) continue
                val body=it.getString(5) ?: ""
                val score=maxOf(Retrieval.keyword(q,body),Retrieval.keyword(q,it.getString(2))*0.5)
                val sim=if(v!=null && it.getString(3)==identity && !it.isNull(6)) Retrieval.cosine(v,Retrieval.unpack(it.getBlob(6))) else null
                val id=it.getString(0)
                if(score>0 || (sim!=null && sim>0)) {
                    val hit=Retrieval.Hit(id,it.getString(1),it.getString(2),it.getString(4)?:"metadata only",body,score,sim)
                    if(score>(lexical[id]?.lexical ?: 0.0)) lexical[id]=hit
                    if(sim!=null && sim>(neural[id]?.semantic ?: 0.0)) neural[id]=hit
                }
            }
        }
        return if(semanticOnly) neural.values.sortedByDescending { it.semantic }.take(limit) else Retrieval.rank(lexical.values+neural.values,limit)
    }
    data class Trial(val mode:String,val millis:Long,val rank:Int?)
    fun compare(tree:Uri,query:String,expectedPath:String):List<Trial> {
        permitted(tree)
        require(readableDatabase.rawQuery("SELECT 1 FROM files WHERE root=? AND path=?",arrayOf(tree.toString(),expectedPath)).use { it.moveToFirst() }) { "Expected path must exactly match an indexed file" }
        modelStatus()
        require(stats(tree).let { it.chunks>0 && it.embedded==it.chunks }) { "Rescan with the current model: all extracted chunks must have vectors" }
        return listOf("Keyword","Semantic","Hybrid").map { mode ->
            val start=System.nanoTime()
            val hits=search(tree,query,mode!="Keyword",mode=="Semantic")
            val elapsed=(System.nanoTime()-start)/1_000_000
            val position=hits.indexOfFirst { it.path==expectedPath }
            Trial(mode,elapsed,if(position<0) null else position+1)
        }
    }
    fun issues(tree:Uri):String {
        permitted(tree)
        val result=mutableListOf<String>()
        readableDatabase.rawQuery("SELECT path,state,detail FROM files WHERE root=? AND state!='indexed' ORDER BY path LIMIT 100",arrayOf(tree.toString())).use {
            while(it.moveToNext()) result.add(it.getString(0)+" · "+it.getString(1)+" "+it.getString(2))
        }
        return result.joinToString("\n").ifBlank { "No incomplete files in current catalog" }
    }
    fun dispose() { encoder?.close(); encoder=null; if(ocrDelegate.isInitialized()) ocr.close(); close() }
}
