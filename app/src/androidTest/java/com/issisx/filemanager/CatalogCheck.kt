package com.issisx.filemanager

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import android.os.Environment
import java.io.File
import java.util.UUID

/** Explicit, disposable-emulator-only catalog integration check. Uses actual Android SQLite and files. */
class CatalogCheck:Instrumentation() {
    override fun onCreate(arguments:Bundle?) {super.onCreate(arguments);start()}
    override fun onStart() {
        val output=Bundle()
        val report=StringBuilder()
        var db:FileCatalog?=null
        var fixture:File?=null
        var dbName:String?=null
        fun checkLine(name:String,condition:Boolean) {
            check(condition){name}
            report.append("PASS: ").append(name).append('\n')
        }
        try {
            check(android.os.Build.FINGERPRINT.contains("generic") ||
                android.os.Build.FINGERPRINT.contains("sdk_gphone") ||
                android.os.Build.HARDWARE in setOf("ranchu","goldfish")){"Run only on a disposable emulator"}
            check(Environment.isExternalStorageManager()){"Grant test app all-files access"}
            val token="catalog-check-"+UUID.randomUUID()
            val scope=Recovery.SearchScope("Download/"+token,false)
            val root=File(Environment.getExternalStorageDirectory(),scope.folder)
            check(root.mkdirs())
            fixture=root
            val name="$token.db"
            dbName=name
            val original=File(root,"Report.ZIP").apply{writeBytes(byteArrayOf(1,2,3,4))}
            val second=File(root,"Small.zip").apply{writeBytes(byteArrayOf(1))}
            File(root,"ignore.txt").writeText("real catalog verification")
            File(root,"nested").mkdir()
            File(root,"nested/hidden.zip").writeBytes(byteArrayOf(9))
            val store=FileCatalog(targetContext,name)
            db=store
            fun reconcile(s:FileCatalog) {
                s.requestRefresh(scope)
                try {s.populate({},{
                    if(s.pending(scope)==0L)throw InterruptedException("scope finished")
                })}catch(e:InterruptedException){check(s.pending(scope)==0L)}
            }
            reconcile(store)
            checkLine("scope complete while global discovery is pending",store.pending(scope)==0L && store.summary().pending>0)
            val first=store.search("*.zip",scope,Recovery.SortOrder.SIZE_DESC)
            checkLine("case-insensitive wildcard, scope, size order",first.matched==2L && first.items.map{it.file.name}==listOf("Report.ZIP","Small.zip"))
            checkLine("size ascending across the same scope",store.search("*.zip",scope,Recovery.SortOrder.SIZE_ASC).items.map{it.file.name}==listOf("Small.zip","Report.ZIP"))
            checkLine("name ascending across the same scope",store.search("*.zip",scope,Recovery.SortOrder.NAME_ASC).items.map{it.file.name}==listOf("Report.ZIP","Small.zip"))
            checkLine("name descending across the same scope",store.search("*.zip",scope,Recovery.SortOrder.NAME_DESC).items.map{it.file.name}==listOf("Small.zip","Report.ZIP"))
            val selected=first.items.first()
            val current=FileActions.currentSource(Environment.getExternalStorageDirectory(),selected)
            checkLine("preflight reads the actual selected path and metadata",current==selected)
            val stale=selected.copy(modified=selected.modified-1000L)
            checkLine("changed metadata blocks a destructive operation",runCatching{FileActions.validatedSource(Environment.getExternalStorageDirectory(),stale)}.isFailure&&selected.file.exists())
            val start=System.nanoTime()
            repeat(20){check(store.search("*.zip",scope,Recovery.SortOrder.SIZE_DESC).matched==2L)}
            report.append("20 cached queries elapsed ms: ").append((System.nanoTime()-start)/1_000_000).append('\n')
            val before=store.revision()
            store.close()
            val reopened=FileCatalog(targetContext,name)
            db=reopened
            checkLine("catalog reopens without recrawl",reopened.search("*.zip",scope,Recovery.SortOrder.SIZE_DESC).matched==2L && reopened.revision()==before)
            check(original.delete())
            second.appendBytes(byteArrayOf(2,3,4,5))
            File(root,"New.zip").writeBytes(byteArrayOf(7,8))
            reconcile(reopened)
            val changed=reopened.search("*.zip",scope,Recovery.SortOrder.SIZE_DESC)
            checkLine("refresh removes missing entries and updates changed files",changed.items.map{it.file.name to it.bytes}==listOf("Small.zip" to 5L,"New.zip" to 2L))
            checkLine("queued work remains durable",reopened.summary().pending>0 && reopened.revision()>before)
            val candidate=changed.items.first{it.file.name=="Small.zip"}
            val target=File(root,"nested/Small.zip").apply{writeText("collision")}
            checkLine("move collision preserves both files",runCatching{FileActions.move(Environment.getExternalStorageDirectory(),candidate,scope.folder+"/nested")}.isFailure&&candidate.file.length()==5L&&target.readText()=="collision")
            check(target.delete())
            val moved=FileActions.move(Environment.getExternalStorageDirectory(),candidate,scope.folder+"/nested")
            reopened.recordChange(moved)
            checkLine("move updates real paths and catalog",!candidate.file.exists()&&moved.destination!!.file.length()==5L&&reopened.search("*.zip",scope,Recovery.SortOrder.SIZE_DESC).matched==1L)
            val deletion=FileActions.delete(Environment.getExternalStorageDirectory(),changed.items.last())
            reopened.recordChange(deletion)
            checkLine("confirmed deletion updates catalog",!deletion.source.file.exists()&&reopened.search("*.zip",scope,Recovery.SortOrder.SIZE_DESC).matched==0L)
            val realFiles=Recovery.scan(root).items
            val groups=Cleanup.rank(realFiles)
            checkLine("cleanup ranks and accounts for real nonempty files without overlap",groups.zipWithNext().all{(a,b)->a.bytes>=b.bytes}&&groups.flatMap{it.members}.map{it.path}.distinct().size==realFiles.count{it.bytes>0}&&groups.sumOf{it.bytes}==realFiles.sumOf{it.bytes})
            val actual=Recovery.list(Environment.getExternalStorageDirectory(),scope.folder+"/nested").items.first{it.file.name=="Small.zip"}
            val sha=DriveOffload.hash(Environment.getExternalStorageDirectory(),actual)
            // Synthetic metadata unit checks: not a Drive upload or remote proof.
            val meta=org.json.JSONObject().put("id","test_id").put("size",actual.bytes.toString()).put("sha256Checksum",sha).put("trashed",false).put("ownedByMe",true).put("capabilities",org.json.JSONObject().put("canDownload",true))
            checkLine("checksum predicate accepts matching size and hash",DriveOffload.matches(meta,"test_id",actual.bytes,sha))
            checkLine("checksum predicate rejects mismatch",!DriveOffload.matches(meta,"test_id",actual.bytes,"0".repeat(64)))
            meta.remove("sha256Checksum")
            checkLine("checksum predicate rejects absent remote checksum",!DriveOffload.matches(meta,"test_id",actual.bytes,sha))
            meta.put("sha256Checksum",sha).put("trashed",true)
            checkLine("checksum predicate rejects trashed file",!DriveOffload.matches(meta,"test_id",actual.bytes,sha))
            output.putString("stream",report.toString()+"CATALOG_CHECK_PASS\n")
        }catch(t:Throwable){
            output.putString("stream",report.toString()+"CATALOG_CHECK_FAIL: "+t.stackTraceToString()+"\n")
        }finally{
            db?.close()
            dbName?.let{targetContext.deleteDatabase(it)}
            fixture?.deleteRecursively()
        }
        finish(if(output.getString("stream")?.contains("CATALOG_CHECK_PASS")==true)Activity.RESULT_OK else Activity.RESULT_CANCELED,output)
    }
}
