package com.issisx.filemanager

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.view.View
import android.widget.*
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private lateinit var index:Index
    private val worker=Executors.newSingleThreadExecutor()
    private lateinit var status:TextView
    private lateinit var coverage:TextView
    private lateinit var results:LinearLayout
    private lateinit var query:EditText
    private lateinit var semantic:CheckBox
    private lateinit var cancel:Button
    private val buttons=mutableListOf<Button>()
    @Volatile private var activeThread:Thread?=null
    private var busy=false
    private var tree:Uri?=null
    private val prefs by lazy { getSharedPreferences("scope",MODE_PRIVATE) }
    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState)
        index=Index(applicationContext)
        tree=prefs.getString("tree",null)?.let(Uri::parse)
        val root=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setPadding(16,16,16,16) }
        setContentView(root)
        fun text(s:String)=TextView(this).apply { text=s; textSize=15f }
        root.addView(text("FILE INTELLIGENCE / INDEX LAB").apply { textSize=20f })
        status=text("Opening catalog"); root.addView(status)
        coverage=text(""); root.addView(coverage)
        fun row(vararg entries:Pair<String,()->Unit>) {
            val bar=LinearLayout(this)
            entries.forEach { (label,action) ->
                val b=Button(this).apply { text=label; setOnClickListener { action() } }
                buttons.add(b); bar.addView(b,LinearLayout.LayoutParams(0,-2,1f))
            }
            root.addView(bar)
        }
        row("Back to files" to { finish() }, "Folder" to { chooseFolder() })
        row("Index folder" to { scan(false) }, "Full rescan" to { scan(true) }, "Issues" to { issues() })
        query=EditText(this).apply { hint="Search file contents"; setSingleLine(true) }; root.addView(query)
        semantic=CheckBox(this).apply { text="Use neural semantic retrieval" }; root.addView(semantic)
        row("Search" to { search() }, "Compare modes" to { benchmark() })
        cancel=Button(this).apply { text="Cancel operation"; isEnabled=false; setOnClickListener { activeThread?.interrupt() } }
        root.addView(cancel)
        val scroll=ScrollView(this); results=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL }
        scroll.addView(results); root.addView(scroll,LinearLayout.LayoutParams(-1,0,1f))
        task { index.modelStatus() }
    }
    private fun chooseFolder() {
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION),1)
    }
    override fun onActivityResult(request:Int,result:Int,data:Intent?) {
        super.onActivityResult(request,result,data)
        if(result!=RESULT_OK) return
        val uri=data?.data ?: return
        when(request) {
            1 -> try {
                contentResolver.takePersistableUriPermission(uri,Intent.FLAG_GRANT_READ_URI_PERMISSION)
                tree=uri; prefs.edit().putString("tree",uri.toString()).apply()
                results.removeAllViews(); task { index.modelStatus() }
            } catch(e:Exception) { status.text="Folder grant failed: "+e.message }
        }
    }
    private fun scope():Uri? {
        if(tree==null) status.text="Select a folder first"
        return tree
    }
    private fun scan(force:Boolean) {
        val current=scope() ?: return
        results.removeAllViews()
        task { index.scan(current,force) { line -> runOnUiThread { if(!isDestroyed) status.text=line } } }
    }
    private fun issues() {
        val current=scope() ?: return
        task {
            val issues=index.issues(current)
            runOnUiThread { if(!isDestroyed) {
                results.removeAllViews()
                results.addView(TextView(this).apply { text=issues; textSize=15f; setTextIsSelectable(true) })
            } }
            "Incomplete coverage (first 100 entries)"
        }
    }
    private fun search() {
        val current=scope() ?: return
        val text=query.text.toString().trim()
        if(text.isEmpty()) { status.text="Enter a search query"; return }
        val neural=semantic.isChecked
        results.removeAllViews()
        task {
            val start=System.nanoTime()
            val hits=index.search(current,text,neural)
            val elapsed=(System.nanoTime()-start)/1_000_000
            runOnUiThread { if(!isDestroyed) showHits(current,hits) }
            hits.size.toString()+" ranked candidates in "+elapsed+" ms"+if(neural) " · hybrid" else " · keyword"
        }
    }
    private fun benchmark() {
        val current=scope() ?: return
        val text=query.text.toString().trim()
        if(text.isEmpty()) { status.text="Enter a query first"; return }
        val expected=EditText(this).apply { hint="Exact indexed relative path"; setSingleLine(true) }
        AlertDialog.Builder(this).setTitle("Known-answer retrieval trial").setMessage("Choose the correct file before running. Measures rank and elapsed time separately for keyword, semantic and hybrid.")
            .setView(expected).setNegativeButton("Cancel",null).setPositiveButton("Run"){_,_->
                val path=expected.text.toString()
                task {
                    val trials=index.compare(current,text,path)
                    val report=trials.joinToString("\n") { it.mode+": "+it.millis+" ms · "+(it.rank?.let { rank->"rank "+rank } ?: "not in top 20") }
                    runOnUiThread { if(!isDestroyed) {
                        results.removeAllViews()
                        results.addView(TextView(this).apply { this.text=report; setTextIsSelectable(true) })
                    } }
                    "One known-answer trial; not aggregate accuracy"
                }
            }.show()
    }
    private fun showHits(current:Uri,hits:List<Retrieval.Hit>) {
        results.removeAllViews()
        for(hit in hits) {
            val view=TextView(this).apply {
                val similarity=hit.semantic?.let { " · cosine %.3f".format(Locale.US,it) } ?: ""
                text=hit.path+"\n"+hit.part+" · keyword %.2f".format(Locale.US,hit.lexical)+similarity+"\n"+hit.text.take(400)
                textSize=15f; setPadding(8,16,8,16); isClickable=true
                setOnClickListener {
                    val uri=DocumentsContract.buildDocumentUriUsingTree(current,hit.id)
                    try {
                        startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri,contentResolver.getType(uri) ?: "*/*").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                    } catch(e:Exception) { status.text="Cannot open file: "+e.message }
                }
            }
            results.addView(view)
            results.addView(View(this).apply { setBackgroundColor(0xff555555.toInt()) },LinearLayout.LayoutParams(-1,1))
        }
        if(hits.isEmpty()) results.addView(TextView(this).apply { text="No matching indexed candidates. Check scan coverage." })
    }
    private fun task(action:()->String) {
        if(busy) return
        busy=true; buttons.forEach{it.isEnabled=false}; cancel.isEnabled=true; status.text="Working..."
        val current=tree
        worker.execute {
            activeThread=Thread.currentThread()
            val message=try { action() } catch(e:InterruptedException) { "Cancelled; partial scan may have committed individual files" }
            catch(e:Exception) { "Error: "+(e.message ?: e.javaClass.simpleName) }
            finally { activeThread=null; Thread.interrupted() }
            val summary=try {
                val model=index.modelStatus()
                if(current==null) model+"\nNo folder selected" else {
                    val s=index.stats(current)
                    model+"\n"+s.files+" files · "+s.chunks+" chunks · "+s.embedded+" current vectors\n"+s.states
                }
            } catch(e:Exception) { "Coverage unavailable: "+e.message }
            runOnUiThread { if(!isDestroyed) {
                status.text=message; coverage.text=summary; busy=false; cancel.isEnabled=false; buttons.forEach{it.isEnabled=true}
            } }
        }
    }
    override fun onDestroy() {
        activeThread?.interrupt()
        worker.execute { index.dispose() }
        worker.shutdown()
        super.onDestroy()
    }
}
