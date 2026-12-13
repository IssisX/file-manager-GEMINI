package com.issisx.filemanager

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.StatFs
import android.provider.Settings
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.*
import androidx.core.content.FileProvider
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors

class RecoveryActivity:Activity() {
    private val worker=Executors.newSingleThreadExecutor()
    private val browseWorker=Executors.newSingleThreadExecutor()
    private val searchWorker=Executors.newSingleThreadExecutor()
    private val contentSearchWorker=Executors.newSingleThreadExecutor()
    private var contentSearchJob:java.util.concurrent.Future<*>?=null
    private var queryGeneration=0L
    private var contentSearching=false
    @Volatile private var contentSearchNote=""
    private val censusWorker=Executors.newSingleThreadExecutor()
    private lateinit var searchIndex:Index
    private var browseJob:java.util.concurrent.Future<*>?=null
    private var searchJob:java.util.concurrent.Future<*>?=null
    private var censusJob:java.util.concurrent.Future<*>?=null
    private var browseGeneration=0L
    private var searchGeneration=0L
    private var censusGeneration=0L
    private var listingPath:String?=null
    private var listing:Recovery.Directory?=null
    private var listingError:String?=null
    private var loadingPath:String?=null
    private var searching=false
    @Volatile private var analyzing=false
    private lateinit var files:FileCatalog
    private var initializedCatalog=false
    private var catalogSummary:FileCatalog.Summary?=null
    private var largestItems=emptyList<Recovery.Item>()
    private var homeFolders=emptyList<FileCatalog.FolderTotal>()
    private var browseFolders=emptyMap<String,FileCatalog.FolderTotal>()
    private var permissionPrompted=false
    private lateinit var analysisStatus:TextView
    private var analysisMessage=""
    private fun storageRoot()=Environment.getExternalStorageDirectory()
    private lateinit var index:Index
    private lateinit var keys:ApiKeyStore
    private lateinit var root:LinearLayout
    private lateinit var status:TextView
    private lateinit var title:TextView
    private lateinit var backButton:Button
    private lateinit var content:LinearLayout
    private lateinit var scroll:ScrollView
    private lateinit var normalContent:LinearLayout
    private lateinit var listPanel:LinearLayout
    private lateinit var listControls:LinearLayout
    private lateinit var fileList:ListView
    private lateinit var fileGrid:GridView
    private lateinit var gridAdapter:BaseAdapter
    private lateinit var viewButton:Button
    private var gridMode=false
    private fun activeFileView():AbsListView=if(gridMode)fileGrid else fileList
    private lateinit var fileAdapter:BaseAdapter
    private var listEntries=emptyList<ListEntry>()
    private var publishedEntries=emptyList<ListEntry>()
    private sealed interface ListEntry {
        data class Folder(val path:String):ListEntry
        data class Entry(val match:Match,val showPath:Boolean=true):ListEntry
    }
    private lateinit var query:EditText
    private lateinit var searchBar:LinearLayout
    private lateinit var selectionBar:LinearLayout
    private lateinit var selectionLabel:TextView
    private lateinit var cancel:Button
    private lateinit var engineRow:LinearLayout
    private lateinit var engineStatus:TextView
    private lateinit var engineIcon:ImageView
    private var searchEngine="Local · file names"
    private var searchUsesAi=false
    private var taskEngine:String?=null
    private var taskUsesAi=false
    private lateinit var offloadJournal:OffloadJournal
    private var driveContinuation:((String)->Unit)?=null
    @Volatile private var activeDriveClient:DriveOffload?=null
    private var driveAccount:DriveOffload.Account?=null
    private var driveTransferState=DriveTransferService.state
    private var handledDriveResultSeq=DriveTransferService.state.resultSequence
    private var notifPermissionAsked=false
    private var inForeground=false
    private val driveTransferListener:(DriveTransferService.ProgressState)->Unit={state->onDriveServiceState(state)}
    private var cleanupGroups=emptyList<Cleanup.Group>()
    private var cleanupCoverage=""
    private data class CleanupReview(val reviewed:Set<Triple<String,Long,Long>>,val groups:List<ReviewGroup>)
    private val cleanupReviews=mutableMapOf<String,CleanupReview>()
    private fun reviewKey(item:Recovery.Item)=Triple(item.path,item.bytes,item.modified)
    private var receipts=emptyList<OffloadJournal.Entry>()
    private val tabs=linkedMapOf<String,Button>()
    private var busy=false
    @Volatile private var running:Thread?=null
    @Volatile private var page="Home"
    @Volatile private var folder=""
    private var sizeSort=false
    private var folderSortMenuOpen=false
    private lateinit var folderOrderLabel:TextView
    private var folderSort=Recovery.SortOrder.NAME_ASC
    private var limit=80
    private var localHits=emptyList<Match>()
    private var searchScope=Recovery.SearchScope()
    private var resultScope=Recovery.SearchScope()
    private var searchSort=Recovery.SortOrder.RELEVANCE
    private var sortMenuOpen=false
    private var searchTerm=""
    private var searchDetail=""
    @Volatile private var contentMatches=emptyList<Match>()
    private var groupParent:ReviewGroup?=null
    private var aiGroups=emptyList<ReviewGroup>()
    private var groupDetail=""
    private var openedGroup:ReviewGroup?=null
    private var duplicates:Recovery.DuplicateScan?=null
    private var indexStats:Index.Stats?=null
    private val selected=linkedMapOf<String,Recovery.Item>()
    // List/scroll position waiting to be restored once entries are loaded again.
    private var pendingListFirst=-1
    private var pendingListOffset=0
    private var pendingScrollY=0
    private var uiReady=false
    private var draftQuery=""
    private var resumeScan=false
    private val bg=Color.rgb(16,18,22)
    private val surface=Color.rgb(24,27,32)
    private val raised=Color.rgb(33,38,45)
    private val line=Color.rgb(48,54,62)
    private val ink=Color.rgb(239,241,245)
    private val muted=Color.rgb(163,172,185)
    private val accent=Color.rgb(237,189,112)
    private val darkInk=Color.rgb(32,24,15)
    private val danger=Color.rgb(246,151,145)
    private val folderTint=Color.rgb(225,178,106)
    private val fileTint=Color.rgb(160,188,215)

    private data class Match(val item:Recovery.Item,val evidence:String="",val part:String="",val semantic:Boolean=false)
    private data class ReviewGroup(val name:String,val reason:String,val members:List<Recovery.Item>,val ai:Boolean=false,val cleanup:Boolean=false,val duplicate:Boolean=false)
    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState)
        CrashReport.install(applicationContext)
        index=Index(applicationContext); searchIndex=Index(applicationContext); keys=ApiKeyStore(this); files=FileCatalog.get(applicationContext); offloadJournal=OffloadJournal(applicationContext)
        permissionPrompted=savedInstanceState?.getBoolean("permissionPrompted") ?: false
        gridMode=getSharedPreferences("file_presentation",MODE_PRIVATE).getBoolean("grid",false)
        root=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setBackgroundColor(bg) }
        setContentView(root)
        root.setOnApplyWindowInsetsListener { v,insets ->
            val sys=insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            val ime=insets.getInsets(WindowInsets.Type.ime())
            v.setPadding(sys.left,sys.top,sys.right,maxOf(sys.bottom,ime.bottom))
            insets
        }
        val header=horizontal().apply { setPadding(dp(16),dp(4),dp(12),dp(4)); gravity=Gravity.CENTER_VERTICAL;setBackgroundColor(surface) }
        backButton=button("‹",false){onBackPressed()}.apply{contentDescription="Back"}
        header.addView(backButton,LinearLayout.LayoutParams(dp(44),dp(44)))
        title=label("Storage",22,ink,true).apply{maxLines=1;ellipsize=TextUtils.TruncateAt.END}
        header.addView(title,LinearLayout.LayoutParams(0,dp(48),1f))
        title.gravity=Gravity.CENTER_VERTICAL
        viewButton=button(if(gridMode)"List" else "Grid",false){toggleFileView()}
        viewButton.contentDescription=if(gridMode)"Show list" else "Show icon grid"
        header.addView(viewButton,LinearLayout.LayoutParams(dp(64),dp(44)).apply{marginEnd=dp(4)})
        header.addView(button("Settings",false){ preferences() })
        root.addView(header)
        searchBar=horizontal().apply { setPadding(dp(12),dp(5),dp(12),dp(8)); gravity=Gravity.CENTER_VERTICAL;setBackgroundColor(surface) }
        query=EditText(this).apply {
            hint="Search files  ·  *.zip"
            setHintTextColor(muted); setTextColor(ink); textSize=14f
            setSingleLine(true); imeOptions=EditorInfo.IME_ACTION_SEARCH
            background=round(raised,12,line); setPadding(dp(14),dp(6),dp(12),dp(6))
            setOnEditorActionListener { _,action,_ -> if(action==EditorInfo.IME_ACTION_SEARCH) { find(); true } else false }
        }
        searchBar.addView(query,LinearLayout.LayoutParams(0,dp(44),1f))
        searchBar.addView(button("Find",true){ find() },LinearLayout.LayoutParams(-2,dp(44)).apply{marginStart=dp(6)})
        root.addView(searchBar)
        root.addView(View(this).apply{setBackgroundColor(line)},LinearLayout.LayoutParams(-1,dp(1)))
        val statusRow=horizontal().apply { gravity=Gravity.CENTER_VERTICAL; setPadding(dp(16),0,dp(12),dp(4)) }
        status=label("",11,muted)
        status.maxLines=2
        statusRow.addView(status,LinearLayout.LayoutParams(0,-2,1f))
        cancel=button("Stop",false){ stopWork() }.apply { visibility=View.GONE }
        statusRow.addView(cancel);root.addView(statusRow)
        analysisStatus=label("",11,muted).apply{setPadding(dp(14),0,dp(14),dp(4));visibility=View.GONE}
        root.addView(analysisStatus)
        engineRow=horizontal().apply{gravity=Gravity.CENTER_VERTICAL;setPadding(dp(14),0,dp(14),dp(4))}
        engineIcon=ImageView(this).apply{setImageResource(R.drawable.ic_ai_outline);visibility=View.GONE;contentDescription="AI"}
        engineRow.addView(engineIcon,LinearLayout.LayoutParams(dp(16),dp(16)).apply{marginEnd=dp(5)})
        engineStatus=label("",11,muted);engineRow.addView(engineStatus);root.addView(engineRow)
        scroll=ScrollView(this).apply { isFillViewport=true; clipToPadding=false }
        content=vertical().apply { setPadding(dp(12),0,dp(12),dp(8)) }
        normalContent=content
        scroll.addView(normalContent);root.addView(scroll,LinearLayout.LayoutParams(-1,0,1f))
        listPanel=vertical().apply{visibility=View.GONE}
        listControls=vertical().apply{setPadding(dp(12),0,dp(12),0)}
        listPanel.addView(listControls)
        fileList=ListView(this).apply{
            divider=null;dividerHeight=0
            setPadding(dp(12),0,dp(12),0)
            clipToPadding=false
            itemsCanFocus=true
        }
        fileAdapter=object:BaseAdapter(){
            override fun getCount()=publishedEntries.size
            override fun getItem(position:Int)=publishedEntries[position]
            override fun getItemId(position:Int)=position.toLong()
            override fun getView(position:Int,convertView:View?,parent:android.view.ViewGroup):View{
                val wrapper=(convertView as? LinearLayout ?: vertical()).apply{removeAllViews()}
                when(val entry=getItem(position)){
                    is ListEntry.Folder->folderRow(entry.path,wrapper)
                    is ListEntry.Entry->{
                        val match=entry.match
                        fileRow(match.item,match.evidence,match.part,entry.showPath,match.semantic,wrapper)
                    }
                }
                return wrapper
            }
        }
        fileList.adapter=fileAdapter
        listPanel.addView(fileList,LinearLayout.LayoutParams(-1,0,1f))
        fileGrid=GridView(this).apply{
            numColumns=GridView.AUTO_FIT;columnWidth=dp(122);stretchMode=GridView.STRETCH_COLUMN_WIDTH
            horizontalSpacing=dp(8);verticalSpacing=dp(8)
            setPadding(dp(12),dp(8),dp(12),dp(8));clipToPadding=false
            visibility=View.GONE
        }
        gridAdapter=object:BaseAdapter(){
            override fun getCount()=publishedEntries.size
            override fun getItem(position:Int)=publishedEntries[position]
            override fun getItemId(position:Int)=position.toLong()
            override fun getView(position:Int,convertView:View?,parent:android.view.ViewGroup):View{
                val wrapper=(convertView as? LinearLayout ?: vertical()).apply{removeAllViews()}
                gridTile(getItem(position),wrapper)
                return wrapper
            }
        }
        fileGrid.adapter=gridAdapter
        listPanel.addView(fileGrid,LinearLayout.LayoutParams(-1,0,1f))
        root.addView(listPanel,LinearLayout.LayoutParams(-1,0,1f))
        selectionBar=horizontal().apply { gravity=Gravity.CENTER_VERTICAL; setPadding(dp(12),dp(4),dp(12),dp(4)); setBackgroundColor(raised) }
        selectionLabel=label("",12,ink,true).apply{maxLines=2}
        selectionBar.addView(selectionLabel,LinearLayout.LayoutParams(0,-2,1f))
        selectionBar.addView(button("×",false){selected.clear();render(false)}.apply{contentDescription="Clear selection"},LinearLayout.LayoutParams(dp(44),dp(44)))
        selectionBar.addView(button("Delete",false){ confirmMutation(selected.values.toList(),null) }.apply{setTextColor(danger);background=round(surface,9,line)})
        selectionBar.addView(button("More ▾",false){ selectionActions() })
        root.addView(selectionBar)
        root.addView(View(this).apply{setBackgroundColor(line)},LinearLayout.LayoutParams(-1,dp(1)))
        val nav=horizontal().apply { setPadding(dp(10),dp(5),dp(10),dp(5)); setBackgroundColor(surface) }
        for(name in listOf("Files","Home")) {
            val b=button(if(name=="Home")"Storage" else name,false){ switch(name) }
            tabs[name]=b
            val icon=if(name=="Home")R.drawable.ic_storage_outline else R.drawable.ic_folder_outline
            b.setCompoundDrawablesWithIntrinsicBounds(icon,0,0,0)
            b.compoundDrawablePadding=dp(7);b.setPadding(dp(16),0,dp(12),0)
            nav.addView(b,LinearLayout.LayoutParams(0,dp(48),1f).apply{if(name=="Home")marginStart=dp(8)})
        }
        root.addView(nav)
        root.requestApplyInsets()
        uiReady=true
        restoreState(savedInstanceState)
        // render(false): a reset would discard the restored scroll position
        // before the folder listing or results have loaded.
        render(false)
        // Reload the restored view's data; never auto-run paid, hashing or
        // authorized work. The reload resets limit/scroll, so put the saved
        // values back afterward for the async results to land on.
        val keepLimit=limit;val keepFirst=pendingListFirst;val keepOffset=pendingListOffset;val keepY=pendingScrollY
        when {
            page=="Largest"->refreshCatalogView()
            savedInstanceState?.getString("page")=="Cleanup"&&granted()->analyzeCleanup()
            page=="Search"&&searchTerm.isNotBlank()&&granted()->find()
        }
        loadLocalReceipts(reconcile=!DriveTransferService.isRunning())
        if(intent?.getStringExtra("open_page")=="Drive"){page="Drive";openedGroup=null;render(false)}
        DriveTransferService.addListener(driveTransferListener)
        limit=keepLimit;pendingListFirst=keepFirst;pendingListOffset=keepOffset;pendingScrollY=keepY
        // The box shows the unsubmitted draft again; results are the active search.
        if(page=="Search"&&draftQuery!=query.text.toString())query.setText(draftQuery)
    }
    override fun onNewIntent(intent:Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if(intent.getStringExtra("open_page")=="Drive")openDrivePage()
    }
    // Place, folder, search and selection survive process death. Views whose data
    // cannot be rebuilt without a paid request or a hash scan (AI groups,
    // duplicates) reopen on Storage instead; Drive transfers reopen from the
    // local SQLite journal without requiring authorization. Restored selection
    // metadata is revalidated before any mutation, as before.
    private fun restoreState(state:Bundle?) {
        if(state==null)return
        val restoredPage=state.getString("page") ?: "Home"
        page=if(restoredPage in setOf("Files","Search","Largest","Drive"))restoredPage else "Home"
        folder=state.getString("folder") ?: ""
        sizeSort=state.getBoolean("sizeSort")
        folderSort=Recovery.SortOrder.entries.firstOrNull{it.name==state.getString("folderSort")} ?: if(sizeSort)Recovery.SortOrder.SIZE_DESC else Recovery.SortOrder.NAME_ASC
        limit=state.getInt("limit",80)
        searchTerm=state.getString("searchTerm") ?: ""
        searchScope=Recovery.SearchScope(state.getString("scopeFolder") ?: "",state.getBoolean("scopeRecursive",true))
        resultScope=Recovery.SearchScope(state.getString("resultFolder") ?: searchScope.folder,state.getBoolean("resultRecursive",searchScope.recursive))
        searchSort=Recovery.SortOrder.entries.firstOrNull{it.name==state.getString("searchSort")} ?: Recovery.SortOrder.RELEVANCE
        // Draft and active search are separate: restore runs the active search,
        // then puts the unsubmitted draft back in the box.
        draftQuery=state.getString("query") ?: ""
        query.setText(if(page=="Search"&&searchTerm.isNotEmpty())searchTerm else draftQuery)
        loadSelection()
        pendingListFirst=state.getInt("listFirst",-1)
        pendingListOffset=state.getInt("listOffset",0)
        pendingScrollY=state.getInt("scrollY",0)
    }
    private fun captureListScroll() {
        // Context.fileList() makes ::fileList ambiguous; uiReady gates instead.
        if(uiReady&&listEntries.isNotEmpty()){
            val active=activeFileView()
            pendingListFirst=active.firstVisiblePosition
            pendingListOffset=active.getChildAt(0)?.top ?: 0
        }
    }
    // The selection lives in a private file, not the saved-state bundle:
    // thousands of long paths can exceed Android's bundle transaction limit
    // and force-close the app. Written on pause/save, read only when the
    // system recreates the activity, so a fresh launch starts unselected.
    private fun selectionFile()=File(filesDir,"selection-state.bin")
    private fun saveSelection() {
        try {
            if(selected.isEmpty()){selectionFile().delete();return}
            val tmp=File(filesDir,"selection-state.tmp")
            java.io.DataOutputStream(java.io.BufferedOutputStream(java.io.FileOutputStream(tmp))).use{out->
                out.writeInt(selected.size)
                selected.values.forEach{item->out.writeUTF(item.path);out.writeLong(item.bytes);out.writeLong(item.modified)}
            }
            if(!tmp.renameTo(selectionFile()))tmp.delete()
        }catch(e:Exception){/* Best-effort; never crash on pause. */}
    }
    private fun loadSelection() {
        try {
            val f=selectionFile();if(!f.isFile)return
            java.io.DataInputStream(java.io.BufferedInputStream(java.io.FileInputStream(f))).use{input->
                repeat(input.readInt()){
                    val path=input.readUTF();val size=input.readLong();val modified=input.readLong()
                    selected[path]=Recovery.Item(File(storageRoot(),path),path,size,modified)
                }
            }
        }catch(e:Exception){selected.clear()}
    }
    override fun onStart() {
        super.onStart()
        inForeground=true
    }
    override fun onPause() {
        saveSelection()
        super.onPause()
    }
    override fun onStop() {
        inForeground=false
        super.onStop()
    }
    private fun dp(value:Int)=(value*resources.displayMetrics.density+0.5f).toInt()
    private fun vertical()=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL}
    private fun horizontal()=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL}
    private fun round(color:Int,radius:Int=5,stroke:Int?=null)=GradientDrawable().apply{
        setColor(color);cornerRadius=dp(radius).toFloat(); if(stroke!=null)setStroke(dp(1),stroke)
    }
    private fun label(text:String,size:Int,color:Int=ink,bold:Boolean=false)=TextView(this).apply{
        this.text=text; textSize=size.toFloat(); setTextColor(color)
        if(bold)setTypeface(typeface,Typeface.BOLD)
    }
    private fun button(text:String,primary:Boolean=false,action:()->Unit)=Button(this).apply {
        this.text=text; isAllCaps=false; textSize=13f; minHeight=dp(44); minimumHeight=dp(44)
        minWidth=0; minimumWidth=0; setPadding(dp(10),0,dp(10),0)
        background=android.graphics.drawable.RippleDrawable(ColorStateList.valueOf(0x20ffffff),round(if(primary)accent else surface,9,if(primary)null else line),null)
        backgroundTintList=null
        setTextColor(if(primary)darkInk else ink)
        setOnClickListener{action()}
    }
    private fun row(vararg actions:Pair<String,()->Unit>,primary:Boolean=false) {
        val bar=horizontal()
        actions.forEachIndexed { i,(name,action) ->
            val b=button(name,primary && i==0){action()}
            bar.addView(b,LinearLayout.LayoutParams(0,dp(44),1f).apply{if(i>0)marginStart=dp(6)})
        }
        content.addView(bar,LinearLayout.LayoutParams(-1,-2).apply{bottomMargin=dp(5)})
    }
    private fun card():LinearLayout {
        val card=vertical().apply{background=round(surface,12,line);setPadding(dp(14),dp(12),dp(14),dp(12))}
        content.addView(card,LinearLayout.LayoutParams(-1,-2).apply{bottomMargin=dp(8)})
        return card
    }
    private fun section(name:String,description:String?=null) {
        content.addView(label(name,14,ink,true).apply{setPadding(dp(3),dp(12),0,dp(6))})
        if(description!=null)content.addView(label(description,12,muted).apply{setPadding(dp(2),0,0,dp(8))})
    }
    private fun message(name:String,description:String) {
        val c=card();c.addView(label(name,16,ink,true));c.addView(label(description,13,muted).apply{setPadding(0,dp(5),0,0)})
    }
    private fun bytes(n:Long)=android.text.format.Formatter.formatFileSize(this,n.coerceAtLeast(0))
    private fun granted()=Environment.isExternalStorageManager()
    private fun allowed():Boolean {
        if(granted()) return true
        status.text="Grant all-files access in Android settings. Private app data remains protected."
        try { startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,Uri.parse("package:"+packageName))) }
        catch(e:Exception){startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))}
        return false
    }
    override fun onSaveInstanceState(outState:Bundle) {
        outState.putBoolean("permissionPrompted",permissionPrompted)
        outState.putString("page",page)
        outState.putString("folder",folder)
        outState.putBoolean("sizeSort",folderSort==Recovery.SortOrder.SIZE_DESC)
        outState.putString("folderSort",folderSort.name)
        outState.putInt("limit",limit)
        outState.putString("searchTerm",searchTerm)
        outState.putString("query",if(uiReady)query.text.toString() else "")
        outState.putString("scopeFolder",searchScope.folder)
        outState.putBoolean("scopeRecursive",searchScope.recursive)
        outState.putString("resultFolder",resultScope.folder)
        outState.putBoolean("resultRecursive",resultScope.recursive)
        outState.putString("searchSort",searchSort.name)
        saveSelection()
        if(uiReady){
            val active=activeFileView()
            outState.putInt("listFirst",active.firstVisiblePosition)
            outState.putInt("listOffset",active.getChildAt(0)?.top ?: 0)
            outState.putInt("scrollY",scroll.scrollY)
        }
        super.onSaveInstanceState(outState)
    }
    override fun onResume() {
        super.onResume()
        if(!::content.isInitialized)return
        if(!granted()) {
            // Losing file access pauses work; it does not erase the user's place
            // or selection. Every file action stays gated on the grant, and
            // mutation preflight revalidates restored metadata before acting.
            if(analyzing)resumeScan=true
            stopAll()
            driveContinuation=null
            status.text="File access required."
            render(false)
            if(!permissionPrompted) {
                permissionPrompted=true
                root.post { if(!isFinishing && !granted()) allowed() }
            }
        } else {
            // Refresh the visible directory after a permission grant or returning
            // from another app, keeping the list where the user left it.
            if(page=="Files"){captureListScroll();invalidateBrowse()}
            if(status.text.toString()=="File access required." || status.text.toString().startsWith("Grant all-files"))status.text=""
            loadLocalReceipts(reconcile=false)
            render(false)
            if(!initializedCatalog){initializedCatalog=true;scan(false)}
            else if(resumeScan){resumeScan=false;scan(false)}
        }
    }
    private fun switch(name:String) {
        page=name;limit=80;openedGroup=null;groupParent=null;sortMenuOpen=false;folderSortMenuOpen=false;render()
        if(name=="Largest")refreshCatalogView()
        if(name=="Drive")loadLocalReceipts(reconcile=false)
    }
    private fun cancelSearch(){
        searchGeneration++;queryGeneration++;searchJob?.cancel(true);contentSearchJob?.cancel(true)
        searching=false;contentSearching=false
    }
    private fun stopAll() {
        browseGeneration++;censusGeneration++;cancelSearch()
        browseJob?.cancel(true);censusJob?.cancel(true)
        activeDriveClient?.cancel()
        running?.interrupt()
        searching=false;analyzing=false
        analysisMessage="";refreshWork()
    }
    private fun stopWork() {
        when {
            DriveTransferService.isRunning() -> DriveTransferService.requestPause()
            busy -> { activeDriveClient?.cancel(); running?.interrupt() }
            searching||contentSearching -> {
                cancelSearch()
                searchDetail="Stopped · "+localHits.size+" retained matches; incomplete search"
                status.text=searchDetail
                if(page=="Search")render(false)
            }
            analyzing -> {
                censusGeneration++;censusJob?.cancel(true);analyzing=false
                analysisMessage="Discovery paused · saved catalog retained"
                refreshCatalogView()
            }
        }
        refreshWork()
    }
    private fun refreshWork() {
        val driveRunning=DriveTransferService.isRunning()
        cancel.visibility=if(driveRunning||busy||searching||contentSearching||analyzing)View.VISIBLE else View.GONE
        cancel.text=when{driveRunning->"Pause Drive";busy->"Stop task";searching||contentSearching->"Stop search";else->"Stop scan"}
        analysisStatus.text=analysisMessage
        analysisStatus.visibility=if(analyzing||page=="Home"&&analysisMessage.isNotBlank())View.VISIBLE else View.GONE
        if(::engineStatus.isInitialized){
            val text=if(driveRunning)"Google Drive · background transfer" else taskEngine ?: if(openedGroup?.ai==true)"Claude · AI suggestions" else when(page){"Search"->searchEngine;"Groups"->if(openedGroup?.ai ?: aiGroups.isNotEmpty())"Claude · AI suggestions" else "Local · review";else->"Local · files & storage"}
            val ai=if(driveRunning)false else if(taskEngine!=null)taskUsesAi else (page=="Search"&&searchUsesAi)||(openedGroup?.ai==true)||(page=="Groups"&&openedGroup==null&&aiGroups.isNotEmpty())
            engineStatus.text=text;engineIcon.visibility=if(ai)View.VISIBLE else View.GONE
            engineRow.visibility=if(driveRunning||ai||page=="Search"||taskEngine!=null)View.VISIBLE else View.GONE
        }
    }
    private fun invalidateBrowse() {
        browseGeneration++;browseJob?.cancel(true)
        listingPath=null;listing=null;loadingPath=null;listingError=null;browseFolders=emptyMap()
    }
    private fun loadDirectory(path:String) {
        if(loadingPath==path)return
        browseJob?.cancel(true)
        val generation=++browseGeneration
        loadingPath=path
        browseJob=browseWorker.submit {
            val result=try { Result.success(Recovery.list(storageRoot(),path)) }
                catch(e:Exception){Result.failure(e)}
            val totals=try {files.folderTotals(path).associateBy{it.path}} catch(e:Exception){emptyMap()}
            ui {
                if(generation==browseGeneration && granted()) {
                    loadingPath=null;listingPath=path;listing=result.getOrNull();browseFolders=totals
                    listingError=result.exceptionOrNull()?.message
                    if(page=="Files"&&folder==path)render(false)
                }
            }
        }
    }
    private fun render(resetScroll:Boolean=true) {
        CrashReport.operation=page+if(page=="Search")" / "+searchSort.name else ""
        title.text=openedGroup?.name ?: when(page){"Files"->"Files";"Search"->"Search";"Groups"->"Review groups";"Largest"->"Largest files";"Copies"->"Duplicate files";"Cleanup"->"Cleanup recommendations";"Drive"->"Drive transfers";else->"Storage"}
        // One chrome everywhere: the search bar stays put on every page.
        // Inside an opened group it hides, because searching would abandon
        // the group; the hint still names what the box means here.
        searchBar.visibility=if(openedGroup==null)View.VISIBLE else View.GONE
        query.hint=if(page=="Files"&&folder.isNotEmpty())"Search "+folder.substringAfterLast('/') else if(page=="Groups")"Describe files to organize" else "Search files · *.zip"
        tabs.forEach{(name,b)->val active=if(name=="Files")page in setOf("Files","Search") else page !in setOf("Files","Search"); b.background=round(if(active)raised else surface,12,if(active)line else null);b.setTextColor(if(active)accent else muted);b.compoundDrawableTintList=ColorStateList.valueOf(if(active)accent else muted);b.setTypeface(b.typeface,if(active)Typeface.BOLD else Typeface.NORMAL)}
        selectionBar.visibility=if(selected.isEmpty())View.GONE else View.VISIBLE
        selectionLabel.text=selected.size.toString()+" selected · "+bytes(selected.values.sumOf{it.bytes})
        refreshWork()
        val showList=openedGroup!=null||page in setOf("Files","Search","Largest")
        scroll.visibility=if(showList)View.GONE else View.VISIBLE
        listPanel.visibility=if(showList)View.VISIBLE else View.GONE
        viewButton.visibility=if(showList&&granted())View.VISIBLE else View.GONE
        viewButton.text=if(gridMode)"List" else "Grid"
        viewButton.contentDescription=if(gridMode)"Show list" else "Show icon grid"
        fileList.visibility=if(gridMode)View.GONE else View.VISIBLE
        fileGrid.visibility=if(gridMode)View.VISIBLE else View.GONE
        backButton.visibility=if(openedGroup!=null||page !in setOf("Home","Files")||folder.isNotEmpty()&&page=="Files")View.VISIBLE else View.GONE
        content=if(showList)listControls else normalContent
        listEntries=emptyList()
        content.removeAllViews()
        // Cached filenames and content snippets stay hidden while access is off.
        if(!granted()&&page!="Home")message("File access required","Grant all-files access to see your files. Your place and selection are kept.")
        else if(openedGroup!=null)groupsPage() else when(page) {
            "Files"->browse()
            "Search"->searchPage()
            "Groups"->groupsPage()
            "Largest"->largestPage()
            "Copies"->copiesPage()
            "Cleanup"->cleanupPage()
            "Drive"->drivePage()
            else->home()
        }
        publishFileEntries()
        if(resetScroll){
            pendingListFirst=-1;pendingScrollY=0
            if(showList)activeFileView().setSelection(0) else scroll.post{scroll.scrollTo(0,0)}
        }else if(showList&&pendingListFirst>=0&&listEntries.isNotEmpty()){
            // Entries are back (folder reloaded, results arrived): return to
            // where the user was instead of the top of the list.
            val first=pendingListFirst;val offset=pendingListOffset;pendingListFirst=-1
            val active=activeFileView()
            active.post{if(listEntries.isNotEmpty()&&active===activeFileView()){
                val position=first.coerceIn(0,listEntries.lastIndex)
                if(gridMode)fileGrid.setSelection(position) else fileList.setSelectionFromTop(position,offset)
            }}
        }else if(!showList&&pendingScrollY>0){
            // Apply only once content is tall enough (results may still be
            // loading); otherwise keep it for the render that brings them.
            val y=pendingScrollY
            scroll.post{
                val child=scroll.getChildAt(0)
                if(child!=null&&child.height>scroll.height){pendingScrollY=0;scroll.scrollTo(0,y)}
            }
        }
    }
    private fun home() {
        val hero=card()
        hero.background=GradientDrawable(GradientDrawable.Orientation.TL_BR,intArrayOf(raised,surface)).apply{
            cornerRadius=dp(16).toFloat();setStroke(dp(1),line)
        }
        hero.setPadding(dp(18),dp(16),dp(18),dp(16))
        val heading=horizontal().apply{gravity=Gravity.CENTER_VERTICAL}
        heading.addView(fileIcon(R.drawable.ic_storage_outline).apply{setColorFilter(accent)},LinearLayout.LayoutParams(dp(20),dp(20)).apply{marginEnd=dp(8)})
        heading.addView(label("Internal storage",13,muted,true))
        hero.addView(heading)
        try {
            val fs=StatFs(storageRoot().absolutePath)
            val total=fs.totalBytes;val free=fs.availableBytes;val used=(total-free).coerceAtLeast(0)
            val fraction=if(total>0)(used.toDouble()/total).coerceIn(0.0,1.0) else 0.0
            hero.addView(label(bytes(free)+" free",32,ink,true).apply{setPadding(0,dp(9),0,dp(2))})
            val usage=horizontal()
            usage.addView(label(bytes(used)+" of "+bytes(total)+" used",12,muted),LinearLayout.LayoutParams(0,-2,1f))
            usage.addView(label((fraction*100).toInt().toString()+"%",13,accent,true))
            hero.addView(usage)
            val bar=ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal).apply{
                max=1000;progress=(fraction*1000).toInt()
                progressTintList=ColorStateList.valueOf(accent);progressBackgroundTintList=ColorStateList.valueOf(line)
            }
            hero.addView(bar,LinearLayout.LayoutParams(-1,dp(10)).apply{topMargin=dp(12);bottomMargin=dp(10)})
            hero.addView(label("Device usage includes apps and protected data.",11,muted))
        }catch(e:Exception){hero.addView(label("Storage totals unavailable",14,muted))}
        if(!granted()){
            row("Allow file access" to {allowed()},primary=true)
            return
        }
        val s=catalogSummary
        section("Recover storage")
        val recovery=vertical().apply{background=round(surface,14,line);setPadding(dp(10),dp(3),dp(10),dp(3))}
        content.addView(recovery,LinearLayout.LayoutParams(-1,-2).apply{bottomMargin=dp(5)})
        recoveryRow(recovery,R.drawable.ic_file_outline,"Largest files","Review files by size",
            if(largestItems.isEmpty())"" else bytes(largestItems.sumOf{it.bytes})+" in "+largestItems.size){switch("Largest")}
        recoveryRow(recovery,R.drawable.ic_copies_outline,"Exact duplicates","Compare contents; keep needed copies",
            duplicates?.let{bytes(it.groups.sumOf{g->g.potentialBytes})+" possible"} ?: ""){
            if(!busy)scanCopies() else status.text="Finish or stop the active task first"
        }
        recoveryRow(recovery,R.drawable.ic_cleanup_outline,"Cleanup","Ranked review opportunities",
            if(cleanupGroups.isEmpty())"" else bytes(cleanupGroups.sumOf{g->g.members.sumOf{it.bytes}})+" to review"){analyzeCleanup()}
        recoveryRow(recovery,R.drawable.ic_ai_outline,"AI groups","Claude-assisted organization",
            if(aiGroups.isEmpty())"" else aiGroups.size.toString()+" groups"){switch("Groups")}
        val pendingReceipts=receipts.count{it.isPending}
        val readyReceipts=receipts.count{it.isReadyForRemoval}
        val driveBadge=if(driveTransferState.running)"Uploading "+driveTransferState.batchPercent+"%" else listOfNotNull(
            if(pendingReceipts>0)"$pendingReceipts pending" else null,
            if(readyReceipts>0)"$readyReceipts verified" else null
        ).joinToString(" · ")
        recoveryRow(recovery,R.drawable.ic_cloud_outline,"Drive transfers","Resume uploads and review verified copies",
            driveBadge,last=true){openDrivePage()}
        section("Largest folders",if(s==null)"Loading catalog…" else s.count.toString()+" files cataloged · "+bytes(s.bytes)+" logical size")
        val foldersCard=vertical().apply{background=round(surface,14,line);setPadding(dp(10),dp(4),dp(10),dp(4))}
        content.addView(foldersCard)
        val largest=homeFolders.firstOrNull()?.bytes ?: 0L
        homeFolders.take(5).forEach{total->
            folderRow(total.path,foldersCard)
            if(largest>0){
                val meter=ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal).apply{
                    max=1000;progress=(total.bytes.toDouble()/largest*1000).toInt().coerceIn(0,1000)
                    progressTintList=ColorStateList.valueOf(folderTint);progressBackgroundTintList=ColorStateList.valueOf(raised)
                    contentDescription="Relative cataloged folder size"
                }
                foldersCard.addView(meter,LinearLayout.LayoutParams(-1,dp(4)).apply{marginStart=dp(46);marginEnd=dp(14);bottomMargin=dp(8)})
            }
        }
        if(s!=null)content.addView(label(s.pending.toString()+" pending directories · "+s.skipped+" skipped · "+s.provisional+" provisional",11,muted).apply{setPadding(dp(3),dp(8),0,dp(6))})
        row((if(analyzing)"Discovering files…" else "Refresh storage catalog") to {scan()})
    }
    private fun recoveryRow(parent:LinearLayout,icon:Int,name:String,description:String,value:String,last:Boolean=false,action:()->Unit){
        val r=horizontal().apply{gravity=Gravity.CENTER_VERTICAL;minimumHeight=dp(59);setPadding(dp(3),dp(7),dp(3),dp(7))}
        r.background=android.graphics.drawable.RippleDrawable(ColorStateList.valueOf(0x16ffffff),null,round(Color.WHITE,8))
        r.addView(iconBadge(icon,accent,36),LinearLayout.LayoutParams(dp(36),dp(36)).apply{marginEnd=dp(10)})
        val details=vertical()
        details.addView(label(name,14,ink,true))
        details.addView(label(description,11,muted).apply{maxLines=2})
        r.addView(details,LinearLayout.LayoutParams(0,-2,1f))
        if(value.isNotBlank())r.addView(label(value,11,accent,true).apply{maxLines=2;gravity=Gravity.END},LinearLayout.LayoutParams(dp(80),-2).apply{marginEnd=dp(6)})
        r.addView(label("›",20,muted))
        parent.addView(r,LinearLayout.LayoutParams(-1,-2))
        if(!last)parent.addView(View(this).apply{setBackgroundColor(line)},LinearLayout.LayoutParams(-1,dp(1)).apply{marginStart=dp(49)})
        r.setOnClickListener{action()}
    }
    private fun iconBadge(res:Int,tint:Int,size:Int):ImageView=fileIcon(res).apply{
        setColorFilter(tint);background=round(raised,9)
        val inset=dp(if(size>=42)10 else 7);setPadding(inset,inset,inset,inset)
    }

    private fun publishFileEntries(){
        publishedEntries=listEntries
        fileAdapter.notifyDataSetChanged()
        gridAdapter.notifyDataSetChanged()
    }
    private fun toggleFileView(){
        if(!granted()||listPanel.visibility!=View.VISIBLE)return
        captureListScroll()
        gridMode=!gridMode
        getSharedPreferences("file_presentation",MODE_PRIVATE).edit().putBoolean("grid",gridMode).apply()
        render(false)
    }
    private fun gridTile(entry:ListEntry,parent:LinearLayout){
        val match=(entry as? ListEntry.Entry)?.match
        val item=match?.item
        val path=if(entry is ListEntry.Folder)entry.path else requireNotNull(item).path
        val folderEntry=entry is ListEntry.Folder
        val total=if(folderEntry)browseFolders[path] else null
        val chosen=item!=null&&selected.containsKey(path)
        val tile=vertical().apply{
            gravity=Gravity.CENTER_HORIZONTAL
            background=round(if(chosen)raised else surface,8,if(chosen)accent else line)
            setPadding(dp(8),dp(5),dp(8),dp(8))
            minimumHeight=dp(158)
        }
        val top=horizontal().apply{gravity=Gravity.CENTER_VERTICAL}
        val type=if(folderEntry)"FOLDER" else item!!.file.extension.uppercase(Locale.ROOT).take(10).ifEmpty{"FILE"}
        top.addView(label(type,10,muted,true).apply{maxLines=1;ellipsize=TextUtils.TruncateAt.END},LinearLayout.LayoutParams(0,dp(44),1f).apply{gravity=Gravity.CENTER_VERTICAL})
        val check=if(item==null)null else CheckBox(this).apply{
            buttonTintList=ColorStateList.valueOf(accent)
            isChecked=chosen
            contentDescription="Select "+item.file.name
            setOnCheckedChangeListener{_,checked->
                if(checked)selected[path]=item else selected.remove(path)
                tile.background=round(if(checked)raised else surface,8,if(checked)accent else line)
                selectionBar.visibility=if(selected.isEmpty())View.GONE else View.VISIBLE
                selectionLabel.text=selected.size.toString()+" selected · "+bytes(selected.values.sumOf{it.bytes})
            }
        }
        if(check!=null)top.addView(check,LinearLayout.LayoutParams(dp(40),dp(44)))
        tile.addView(top,LinearLayout.LayoutParams(-1,dp(44)))
        tile.addView(iconBadge(if(folderEntry)R.drawable.ic_folder_outline else R.drawable.ic_file_outline,if(folderEntry)folderTint else fileTint,50),LinearLayout.LayoutParams(dp(50),dp(50)))
        tile.addView(label(path.substringAfterLast('/'),13,ink,true).apply{
            maxLines=2;ellipsize=TextUtils.TruncateAt.END;gravity=Gravity.CENTER
        },LinearLayout.LayoutParams(-1,dp(38)))
        val size=if(folderEntry)total?.let{bytes(it.bytes)+" · "+it.count+" files"} ?: "Size pending" else bytes(item!!.bytes)
        tile.addView(label(size,11,muted).apply{maxLines=1;ellipsize=TextUtils.TruncateAt.END;gravity=Gravity.CENTER},LinearLayout.LayoutParams(-1,dp(20)))
        if(match!=null&&match.evidence.isNotBlank()){
            tile.addView(label(if(match.semantic)"AI match" else "Text match",11,accent).apply{gravity=Gravity.CENTER})
        }
        tile.setOnClickListener{
            if(folderEntry){folder=path;page="Files";openedGroup=null;groupParent=null;limit=80;render()}
            else if(selected.isNotEmpty())check?.let{it.isChecked=!it.isChecked}
            else open(item!!)
        }
        if(check!=null)tile.setOnLongClickListener{check.isChecked=!check.isChecked;true}
        parent.addView(tile,LinearLayout.LayoutParams(-1,-2))
    }
    private fun folderRow(path:String,parent:LinearLayout=content) {
        val c=fileLine(parent)
        val r=horizontal().apply{gravity=Gravity.CENTER_VERTICAL;minimumHeight=dp(46)}
        r.addView(iconBadge(R.drawable.ic_folder_outline,folderTint,34),LinearLayout.LayoutParams(dp(34),dp(34)).apply{marginEnd=dp(10)})
        val details=vertical()
        details.addView(label(path.substringAfterLast('/'),14,ink).apply{maxLines=1;ellipsize=TextUtils.TruncateAt.END})
        val total=if(page=="Home")homeFolders.firstOrNull{it.path==path} else browseFolders[path]
        if(total!=null)details.addView(label(total.count.toString()+" cataloged",11,muted))
        else details.addView(label("Size not yet cataloged",11,muted))

        r.addView(details,LinearLayout.LayoutParams(0,-2,1f))
        if(total!=null)r.addView(label(bytes(total.bytes),12,ink,true),LinearLayout.LayoutParams(-2,-2).apply{marginEnd=dp(10)})
        r.addView(label("›",18,muted))
        c.addView(r)
        c.setOnClickListener{folder=path;page="Files";openedGroup=null;groupParent=null;limit=80;render()}
    }
    private fun fileIcon(res:Int)=ImageView(this).apply{setImageResource(res);scaleType=ImageView.ScaleType.CENTER_INSIDE}
    private fun fileLine(parent:LinearLayout=content):LinearLayout {
        val outer=vertical().apply{setPadding(dp(2),0,dp(2),0)}
        val body=vertical()
        outer.addView(body)
        outer.addView(View(this).apply{setBackgroundColor(line)},LinearLayout.LayoutParams(-1,dp(1)))
        parent.addView(outer)
        return body
    }
    private fun fileRow(item:Recovery.Item,evidence:String="",part:String="",showPath:Boolean=true,semantic:Boolean=false,parent:LinearLayout=content) {
        val c=fileLine(parent)
        val r=horizontal().apply{gravity=Gravity.CENTER_VERTICAL;minimumHeight=dp(48)}
        r.background=round(if(selected.containsKey(item.path))raised else bg,8)
        val checkbox=CheckBox(this).apply {
            buttonTintList=ColorStateList.valueOf(accent)
            isChecked=selected.containsKey(item.path)
            contentDescription="Select "+item.file.name
            setOnCheckedChangeListener{_,checked->
                if(checked)selected[item.path]=item else selected.remove(item.path)
                r.background=round(if(checked)raised else bg,8)
                selectionBar.visibility=if(selected.isEmpty())View.GONE else View.VISIBLE
                selectionLabel.text=selected.size.toString()+" selected · "+bytes(selected.values.sumOf{it.bytes})
            }
        }
        r.addView(checkbox,LinearLayout.LayoutParams(dp(44),dp(48)))
        r.addView(iconBadge(R.drawable.ic_file_outline,fileTint,32),LinearLayout.LayoutParams(dp(32),dp(32)).apply{marginEnd=dp(8)})
        val details=vertical()
        details.addView(label(item.file.name,14,ink).apply{maxLines=2;ellipsize=TextUtils.TruncateAt.END})
        if(showPath)details.addView(label(item.path.substringBeforeLast('/',"Internal storage"),11,muted).apply{maxLines=1;ellipsize=TextUtils.TruncateAt.MIDDLE})
        r.addView(details,LinearLayout.LayoutParams(0,-2,1f))
        r.addView(label(bytes(item.bytes),12,ink,true).apply{gravity=Gravity.END},LinearLayout.LayoutParams(-2,-2).apply{marginStart=dp(8)})
        r.setOnClickListener{if(selected.isNotEmpty())checkbox.isChecked=!checkbox.isChecked else open(item)};r.isClickable=true
        r.setOnLongClickListener{checkbox.isChecked=!checkbox.isChecked;true}
        c.addView(r)
        if(evidence.isNotBlank()) {
            c.addView(label((if(semantic)"AI · " else "Text · ")+part.ifBlank{"Indexed content"},11,accent).apply{setPadding(dp(6),dp(8),0,0)})
            c.addView(label(evidence.take(300),12,muted).apply{setPadding(dp(6),dp(2),dp(6),0);maxLines=5;ellipsize=TextUtils.TruncateAt.END})
        }
    }
    private fun folderEntries(data:Recovery.Directory):List<ListEntry>{
        val order=folderSort
        val name=compareBy<String>{it.substringAfterLast('/').lowercase(Locale.ROOT)}.thenBy{it}
        val folders=when(order){
            Recovery.SortOrder.SIZE_DESC,Recovery.SortOrder.SIZE_ASC->{
                val direction=if(order==Recovery.SortOrder.SIZE_DESC)-1 else 1
                data.folders.sortedWith(compareBy<String>{browseFolders[it]==null}
                    .thenComparator{left,right->
                        val l=browseFolders[left]?.bytes;val r=browseFolders[right]?.bytes
                        if(l!=null&&r!=null)direction*l.compareTo(r) else 0
                    }.then(name))
            }
            Recovery.SortOrder.NAME_DESC->data.folders.sortedWith(name.reversed())
            else->data.folders.sortedWith(name)
        }
        val items=order.sorted(data.items){it}
        return folders.map{ListEntry.Folder(it)}+items.map{ListEntry.Entry(Match(it),false)}
    }
    private fun browse() {
        if(!granted()) {
            message("Storage access required","Allow access to browse and search the files on this device.")
            row("Allow file access" to {allowed()},primary=true);return
        }
        val bar=horizontal().apply{gravity=Gravity.CENTER_VERTICAL;setPadding(dp(4),dp(4),dp(4),dp(4))}
        val location=vertical()
        location.addView(label(if(folder.isEmpty())"Internal storage" else folder.substringAfterLast('/'),17,ink,true).apply{maxLines=1;ellipsize=TextUtils.TruncateAt.END})
        if(folder.isNotEmpty())location.addView(label("/"+folder,11,muted).apply{maxLines=1;ellipsize=TextUtils.TruncateAt.MIDDLE})
        bar.addView(location,LinearLayout.LayoutParams(0,-2,1f))
        content.addView(bar)
        val choices=vertical().apply {
            background=round(raised,10,line);setPadding(dp(6),dp(6),dp(6),dp(2))
            visibility=if(folderSortMenuOpen)View.VISIBLE else View.GONE
        }
        val actions=horizontal().apply{gravity=Gravity.CENTER_VERTICAL}
        folderOrderLabel=label(folderSort.label+" ▾",13,accent,true).apply{
            gravity=Gravity.CENTER;minimumHeight=dp(44);background=round(raised,8,line)
            contentDescription="Folder sort"
            setOnClickListener{
                CrashReport.operation="Files / open folder sort"
                folderSortMenuOpen=!folderSortMenuOpen
                choices.visibility=if(folderSortMenuOpen)View.VISIBLE else View.GONE
            }
        }
        actions.addView(folderOrderLabel,LinearLayout.LayoutParams(0,dp(44),1.4f))
        actions.addView(button("Select",false){selectListed()},LinearLayout.LayoutParams(0,dp(44),1f).apply{marginStart=dp(6)})
        actions.addView(button("More ▾",false){
            AlertDialog.Builder(this).setTitle("Folder actions").setItems(arrayOf("Organize folder with AI","Refresh folder")){_,i->if(i==0)group(folderScope=true) else {invalidateBrowse();render(false)}}.show()
        },LinearLayout.LayoutParams(0,dp(44),1f).apply{marginStart=dp(6)})
        content.addView(actions,LinearLayout.LayoutParams(-1,-2).apply{bottomMargin=dp(6)})
        val orders=listOf(Recovery.SortOrder.NAME_ASC,Recovery.SortOrder.NAME_DESC,Recovery.SortOrder.SIZE_DESC,Recovery.SortOrder.SIZE_ASC,Recovery.SortOrder.DATE_DESC,Recovery.SortOrder.DATE_ASC,Recovery.SortOrder.TYPE_ASC)
        val optionButtons=linkedMapOf<Recovery.SortOrder,Button>()
        orders.chunked(2).forEach{pair->
            val lineRow=horizontal()
            pair.forEachIndexed{index,order->
                val choice=button(order.label,order==folderSort){
                    CrashReport.operation="Files / sort "+order.name
                    folderSort=order;folderSortMenuOpen=false;choices.visibility=View.GONE
                    folderOrderLabel.text=order.label+" ▾"
                    optionButtons.forEach{(mode,b)->
                        b.background=round(if(mode==order)raised else surface,8,if(mode==order)accent else line)
                        b.setTextColor(if(mode==order)accent else ink)
                    }
                    // Reorder the already loaded directory; no screen rebuild or new scan.
                    if(listingPath==folder)listing?.let{data->
                        listEntries=folderEntries(data);publishFileEntries()
                        activeFileView().setSelection(0)
                    }
                }
                optionButtons[order]=choice
                lineRow.addView(choice,LinearLayout.LayoutParams(0,dp(44),1f).apply{if(index>0)marginStart=dp(6)})
            }
            if(pair.size==1)lineRow.addView(View(this),LinearLayout.LayoutParams(0,dp(44),1f))
            choices.addView(lineRow,LinearLayout.LayoutParams(-1,-2).apply{bottomMargin=dp(4)})
        }
        content.addView(choices)
        if(listingPath!=folder) {
            content.addView(label("Opening folder…",13,muted))
            loadDirectory(folder);return
        }
        val data=listing
        if(data==null) {
            message("Folder unavailable",listingError ?: "Cannot read this location.")
            return
        }
        section(data.folders.size.toString()+" folders · "+data.items.size+" files"+if(data.skipped>0)" · "+data.skipped+" unavailable" else "")
        listEntries=folderEntries(data)
        if(data.folders.isEmpty()&&data.items.isEmpty())message("Empty folder","No accessible entries.")
    }
    private fun largestPage() {
        row("Select ▾" to {selectListed()},"Organize largest" to {group()})
        val s=catalogSummary
        section("Largest cataloged files",if(s==null)"Loading saved entries…" else s.count.toString()+" cataloged · "+s.pending+" directories pending · provisional until verified")
        listEntries=largestItems.map{ListEntry.Entry(Match(it))}
        if((s?.count ?: 0L)>largestItems.size)row("Load more" to {limit=largestItems.size+160;refreshCatalogView()})
        if(largestItems.isEmpty())message("Discovering files","Largest files appear as discoveries are committed. No full scan is required.")
    }
    private fun scopeLabel(scope:Recovery.SearchScope)=
        (if(scope.folder.isEmpty())"Internal storage" else "/"+scope.folder)+if(scope.recursive)" · subfolders" else " · this level only"
    private fun chooseScope() {
        val paths=listOf("",folder,searchScope.folder).distinct()
        val options=paths.map{if(it.isEmpty())"Internal storage" else "/"+it}+"Choose folder…"
        AlertDialog.Builder(this).setTitle("Search location").setItems(options.toTypedArray()){_,i->
            if(i==paths.size)pickScope(searchScope.folder) else setScope(paths[i])
        }.show()
    }
    private fun pickScope(path:String,dialogTitle:String="Search location",onPicked:(String)->Unit={setScope(it)}) {
        browseWorker.submit {
            try {
                val dirs=Recovery.list(storageRoot(),path).folders.sorted()
                ui {
                    if(!granted())return@ui
                    val options=listOf("Use this folder")+(if(path.isNotEmpty())listOf("Up one level") else emptyList())+dirs.map{it.substringAfterLast('/')}
                    AlertDialog.Builder(this).setTitle(dialogTitle+"\n"+(if(path.isEmpty())"Internal storage" else "/"+path))
                        .setItems(options.toTypedArray()){_,i->
                            if(i==0)onPicked(path)
                            else if(path.isNotEmpty()&&i==1)pickScope(path.substringBeforeLast('/',""),dialogTitle,onPicked)
                            else pickScope(dirs[i-(if(path.isEmpty())1 else 2)],dialogTitle,onPicked)
                        }.show()
                }
            }catch(e:Exception){update("Folder unavailable: "+e.message)}
        }
    }
    private fun setScope(path:String) {
        searchScope=Recovery.SearchScope(path,searchScope.recursive)
        if(query.text.isNotBlank())find() else render()
    }
    private fun orderedHits()=localHits
    private fun visibleHits():List<Match>{
        val active=activeFileView()
        val start=active.firstVisiblePosition.coerceAtLeast(0)
        val end=(active.lastVisiblePosition+1).coerceAtMost(publishedEntries.size)
        return if(start<end)publishedEntries.subList(start,end).mapNotNull{(it as? ListEntry.Entry)?.match} else emptyList()
    }
    // Inline choices deliberately avoid the modal single-choice dialog used by the failing interaction.
    private fun selectSort(next:Recovery.SortOrder) {
        sortMenuOpen=false
        if(next==searchSort){render(false);return}
        searchSort=next
        if(searchTerm.isNotEmpty()){
            searchDetail="Sorting saved results…"
            status.text=searchDetail
            startCatalogSearch(false,false,true)
        }else render(false)
    }
    private fun searchPage() {
        row("Location: "+(if(searchScope.folder.isEmpty())"Storage" else searchScope.folder.substringAfterLast('/')) to {chooseScope()},
            (if(searchScope.recursive)"Subfolders: on" else "Subfolders: off") to {
                searchScope=searchScope.copy(recursive=!searchScope.recursive)
                if(query.text.isNotBlank())find() else render()
            })
        val choices=vertical().apply {
            background=round(surface,6,line)
            setPadding(dp(5),dp(5),dp(5),dp(5))
            visibility=if(sortMenuOpen)View.VISIBLE else View.GONE
        }
        row("Sort ▾" to {
            // Opening the chooser must not replace the list, start a query, or create a window.
            CrashReport.operation="Search / open sort"
            sortMenuOpen=!sortMenuOpen
            choices.visibility=if(sortMenuOpen)View.VISIBLE else View.GONE
        },"Select ▾" to {selectResults()},"More ▾" to {
            AlertDialog.Builder(this).setTitle("Search actions").setItems(arrayOf("AI group results","Refresh location","Back to folders")){_,i->
                when(i){0->group();1->find(true);2->switch("Files")}
            }.show()
        })
        Recovery.SortOrder.entries.chunked(3).forEach { options->
            val lineRow=horizontal()
            options.forEachIndexed { index,order->
                val choice=button(order.label,order==searchSort){selectSort(order)}
                choice.contentDescription=order.label
                choice.isSelected=order==searchSort
                choice.textSize=12f
                choice.setPadding(dp(4),0,dp(4),0)
                lineRow.addView(choice,LinearLayout.LayoutParams(0,dp(44),1f).apply{if(index>0)marginStart=dp(4)})
            }
            choices.addView(lineRow,LinearLayout.LayoutParams(-1,-2).apply{bottomMargin=dp(4)})
        }
        content.addView(choices,LinearLayout.LayoutParams(-1,-2).apply{bottomMargin=dp(4)})
        content.addView(label(searchSort.label+" · "+scopeLabel(resultScope),11,muted))
        if(searchTerm.isEmpty()) {message("Search by name or content","Wildcards: *.zip, report-??.pdf, Download/**/*.apk. Plain text also searches indexed contents.");return}
        if(localHits.isEmpty())message(if(searching||contentSearching)"Searching…" else "No catalog matches",if(searching||contentSearching)"Results appear as discoveries are committed." else "Catalog coverage may be incomplete. Try another pattern or refresh the location.")
        else section(localHits.size.toString()+" loaded results")
        listEntries=localHits.map{ListEntry.Entry(it)}
    }

    private fun groupsPage() {
        val g=openedGroup
        if(g!=null) {
            if(g.duplicate&&g.members.size>1){
                val targets=duplicateOffloadTargets(g.members,selected.keys)
                val offloadLabel=if(g.members.any{selected.containsKey(it.path)})"Offload selected ("+targets.size+")" else "Offload extras ("+targets.size+")"
                row("Select extras (keep 1)" to {
                    g.members.forEach{selected.remove(it.path)}
                    val extras=g.members.drop(1)
                    extras.forEach{selected[it.path]=it}
                    status.text="Selected "+extras.size+" redundant copies · keeping "+g.members.first().path
                    render(false)
                },offloadLabel to {
                    startOffload(duplicateOffloadTargets(g.members,selected.keys))
                },primary=true)
            }else{
                row("Select ▾" to {selectListed()},"Offload" to {startOffload(g.members)})
            }
            if(g.cleanup){
                val review=cleanupReviews[g.name]
                val examined=review?.reviewed?.size ?: 0
                section("Claude review: "+examined+" / "+g.members.size+" files")
                row("Analyze next batch" to {analyzeGroup(g)},"AI review groups" to {
                    val groups=review?.groups.orEmpty().sortedByDescending{it.members.sumOf{f->f.bytes}}
                    if(groups.isEmpty())status.text="No AI review groups yet" else AlertDialog.Builder(this).setTitle("AI review groups").setItems(groups.map{it.name+" · "+bytes(it.members.sumOf{f->f.bytes})}.toTypedArray()){_,i->groupParent=g;openedGroup=groups[i];render()}.show()
                })
            }
            section(g.members.size.toString()+" files · "+bytes(g.members.sumOf{it.bytes}),g.reason)
            listEntries=g.members.map{ListEntry.Entry(Match(it))}
            return
        }
        row("AI organize" to {group()})
        if(aiGroups.isEmpty()){message("Organize scattered files","Use the search field for a goal, or organize the largest accessible files. AI reviews bounded candidate sets using paths and extracted content.");return}
        section("AI review groups",groupDetail)
        aiGroups.forEach{groupCard(it)}
    }
    private fun groupCard(g:ReviewGroup) {
        val c=card()
        c.addView(label(g.name,16,ink,true))
        if(g.ai)c.addView(label("✧ Claude · suggested group",11,muted))
        c.addView(label(g.members.size.toString()+" files · "+bytes(g.members.sumOf{it.bytes}),13,accent,true))
        c.addView(label(g.reason,13,muted).apply{setPadding(0,dp(5),0,dp(6))})
        c.setOnClickListener{if(openedGroup?.cleanup==true)groupParent=openedGroup;openedGroup=g;limit=80;render()}
    }
    private fun copiesPage() {
        row("Scan copies" to {scanCopies()})
        val result=duplicates
        if(result==null){message("Exact duplicates","Compare SHA-256 hashes of same-size files at least 1 MiB. No files are removed.");return}
        section("Potential savings "+bytes(result.groups.sumOf{it.potentialBytes}),result.groups.size.toString()+" groups · "+result.unreadable+" failed hashes · "+bytes(result.hashedBytes)+" read. Keep one copy; dependencies and backup are not verified.")
        result.groups.take(limit).forEach{g->
            groupCard(ReviewGroup(bytes(g.potentialBytes)+" potential savings","Exact content hash at scan time. Review each location before acting.",g.members,duplicate=true))
        }
        if(result.groups.size>limit)row("Show more" to {limit+=80;render(false)})
    }
    private fun refreshCatalogView() {
        if(!granted())return
        val count=maxOf(160,limit+80)
        browseWorker.submit {
            try {
                val summary=files.summary()
                val largest=files.largest(count)
                val folders=files.folderTotals("")
                ui {
                    if(granted()){
                        catalogSummary=summary;largestItems=largest;homeFolders=folders
                        if(page=="Home"||page=="Largest")render(false)
                    }
                }
            }catch(e:Exception){update("Catalog read failed: "+e.message)}
        }
    }
    private fun scan(refresh:Boolean=true) {
        if(!allowed())return
        if(analyzing)return
        analyzing=true
        val generation=++censusGeneration
        analysisMessage="Loading saved catalog · browse and search remain available"
        refreshWork()
        censusJob=censusWorker.submit {
            var lastPublish=0L
            fun publish(force:Boolean=false){
                val now=System.nanoTime()
                if(!force && now-lastPublish<1_500_000_000L)return
                lastPublish=now
                val summary=files.summary()
                val largest=files.largest(160)
                val folders=files.folderTotals("")
                val visibleFolder=if(page=="Files")folder else null
                val visibleTotals=visibleFolder?.let{p->if(p.isEmpty())folders.associateBy{it.path} else files.folderTotals(p).associateBy{it.path}}
                ui {
                    if(generation==censusGeneration&&granted()){
                        catalogSummary=summary;homeFolders=folders
                        if(limit<=160)largestItems=largest
                        analysisMessage=summary.count.toString()+" cataloged · "+summary.pending+" directories pending · "+summary.skipped+" skipped · "+summary.provisional+" provisional"
                        refreshWork()
                        if(page=="Home"||page=="Largest")render(false)
                        else if(page=="Files"&&visibleFolder==folder&&listingPath==folder&&visibleTotals!=null&&visibleTotals!=browseFolders){
                            browseFolders=visibleTotals;render(false)
                        }
                    }
                }
            }
            try {
                publish(true)
                if(refresh)files.requestRefresh()
                if(files.summary().pending>0)files.populate({line->ui{
                    if(generation==censusGeneration){analysisMessage=line;refreshWork()}
                }},{publish()})
                publish(true)
                val final=files.summary()
                ui {
                    if(generation==censusGeneration&&granted()){
                        catalogSummary=final;analyzing=false
                        analysisMessage=final.count.toString()+" cataloged · "+final.skipped+" skipped · "+final.provisional+" provisional"
                        refreshWork()
                        if(page=="Home"||page=="Largest")render(false)
                        if(page=="Largest"&&limit>160)refreshCatalogView()
                        if(final.pending>0)scan(false)
                    }
                }
            }catch(e:Exception){ui{
                if(generation==censusGeneration){
                    analyzing=false;analysisMessage="Discovery stopped: "+(e.message ?: e.javaClass.simpleName);refreshWork()
                    if(page=="Home"||page=="Largest")render(false)
                }
            }}
        }
    }
    private fun indexBatch() {
        if(!allowed())return
        runTask("Local · content indexing") {
            val s=files.snapshot()
            require(s.items.isNotEmpty()){"No cataloged files yet"}
            val report=index.scanShared(s,{ui{taskEngine="Local AI · embedding content";taskUsesAi=true;refreshWork()}}){update(it)}
            val stats=index.sharedStats(s)
            ui{indexStats=stats;status.text=report;render(false)}
        }
    }
    private fun scanCopies() {
        if(!allowed())return
        page="Copies";limit=80;duplicates=null;render()
        runTask {
            val s=files.snapshot()
            require(s.items.isNotEmpty()){"No cataloged files yet"}
            val result=Recovery.duplicates(s){update(it)}
            check(granted())
            ui{duplicates=result;status.text="Duplicate scan · "+result.elapsedMs+" ms · catalog candidates only";render()}
        }
    }
    private fun find(forceLive:Boolean=false,reorder:Boolean=false) {
        if(!allowed())return
        val term=if(reorder)searchTerm else query.text.toString().trim()
        if(term.isEmpty()||term.length>512){status.text="Enter a search pattern of 1–512 characters";return}
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(query.windowToken,0)
        if(!reorder){
            sortMenuOpen=false
            cancelSearch()
            if(page=="Files")searchScope=Recovery.SearchScope(folder,true)
            else if(page!="Search")searchScope=Recovery.SearchScope()
            resultScope=searchScope
            searchTerm=term
            contentMatches=emptyList();contentSearchNote=""
            searchEngine="Local · file names";searchUsesAi=false;localHits=emptyList()
        }
        page="Search";openedGroup=null;groupParent=null;limit=80
        searchDetail=if(reorder)"Sorting saved results…" else "Searching saved catalog…"
        status.text=searchDetail
        val pattern=Recovery.NamePattern(term)
        if(!reorder&&!pattern.wildcard){
            contentSearching=true
            val request=queryGeneration
            val scope=resultScope
            contentSearchJob=contentSearchWorker.submit{
                try{
                    val indexed=searchIndex.sharedSearch(storageRoot(),term,80,scope)
                    val base=storageRoot().canonicalFile
                    val evidence=indexed.first.mapNotNull{hit->
                        val f=File(base,hit.path);val item=Recovery.Item(f,hit.path,f.length(),f.lastModified())
                        if(Recovery.unchanged(item))Match(item,hit.text,hit.part,(hit.semantic ?: 0.0)>0.0) else null
                    }
                    val neural=indexed.second.startsWith("Neural model:")
                    val engine=if(neural){if(evidence.any{it.semantic})"Local AI · semantic + text search" else "Local AI · query encoded; no semantic matches"} else "Local · text + file names"
                    ui{if(request==queryGeneration&&granted()){
                        contentMatches=evidence;contentSearchNote=" · "+evidence.size+" indexed candidates"
                        contentSearching=false;searchUsesAi=neural;searchEngine=engine
                        if(page=="Search")startCatalogSearch(false,false,false) else refreshWork()
                    }}
                }catch(e:InterruptedException){}
                catch(e:Exception){ui{if(request==queryGeneration){
                    contentSearching=false;contentSearchNote=" · content retrieval unavailable"
                    if(page=="Search")startCatalogSearch(false,false,false) else refreshWork()
                }}}
            }
        }
        startCatalogSearch(forceLive,!reorder,true)
    }
    /** Sorting only changes the catalog query; semantic inference has its own query lifetime. */
    private fun startCatalogSearch(forceLive:Boolean,prioritize:Boolean,resetScroll:Boolean){
        searchJob?.cancel(true)
        val generation=++searchGeneration
        val term=searchTerm
        val scope=resultScope
        val sort=searchSort
        val evidence=contentMatches
        val note=contentSearchNote
        searching=true
        if(resetScroll)render() else refreshWork()
        searchJob=searchWorker.submit{
            try{
                fun publish(){
                    val queryStart=System.nanoTime()
                    val result=files.search(term,scope,sort)
                    val queryMs=(System.nanoTime()-queryStart)/1_000_000
                    val pending=files.pending(scope)
                    val ranked=linkedMapOf<String,Match>()
                    evidence.forEach{ranked[it.item.path]=it}
                    result.items.forEach{ranked.putIfAbsent(it.path,Match(it))}
                    val matches=sort.sorted(ranked.values.toList()){it.item}
                    val detail=result.matched.toString()+" catalog name matches"+note+" · "+pending+" directories pending · "+queryMs+" ms"+
                        if(result.matched>5000)" · up to 5,000 name matches; refine pattern" else ""
                    ui{if(generation==searchGeneration&&granted()){
                        val changed=localHits!=matches
                        localHits=matches;searchDetail=detail;status.text=detail
                        if(page=="Search"&&changed)render(false)
                    }}
                }
                // Cached results are available independently of discovery or neural retrieval.
                publish()
                if(forceLive)files.requestRefresh(scope)
                else if(prioritize&&(files.pending(scope)>0||scope.folder.isNotEmpty()))files.prioritize(scope)
                if(files.pending(scope)>0)ui{if(generation==searchGeneration&&!analyzing)scan(false)}
                var revision=files.revision()
                while(files.pending(scope)>0&&!Thread.currentThread().isInterrupted){
                    Thread.sleep(1500)
                    val next=files.revision()
                    if(next!=revision){publish();revision=next}
                    if(!analyzing&&files.pending(scope)>0)break
                }
                publish()
                ui{if(generation==searchGeneration){searching=false;refreshWork();if(page=="Search"&&localHits.isEmpty())render(false)}}
            }catch(e:Exception){ui{if(generation==searchGeneration){
                searching=false;searchDetail="Search incomplete: "+(e.message ?: e.javaClass.simpleName);status.text=searchDetail
                refreshWork();if(page=="Search")render(false)
            }}}
        }
    }
    private fun group(folderScope:Boolean=false) {
        if(busy)return
        if(!allowed())return
        if(!keys.configured()){preferences();return}
        val term=if(page=="Search")searchTerm else if(page=="Groups")query.text.toString().trim() else ""
        val explicit=selected.values.toList()
        val targetFolder=folder
        val searchResults=if(term==searchTerm)orderedHits().map{it.item} else emptyList()
        if(explicit.isEmpty()&&!folderScope&&term.isNotEmpty()&&term!=searchTerm){
            find()
            return
        }
        runTask("Local · preparing file evidence") {
            val scoped=if(explicit.isEmpty()&&folderScope)files.search("*",Recovery.SearchScope(targetFolder,true),Recovery.SortOrder.SIZE_DESC,80) else null
            val candidates=when {
                explicit.isNotEmpty()->explicit
                scoped!=null->scoped.items
                term.isNotEmpty()->searchResults
                else->files.largest(80)
            }
            val available=when {scoped!=null->scoped.matched;explicit.isEmpty()&&term.isBlank()->files.summary().count;else->candidates.size.toLong()}
            val items=candidates.filter(Recovery::unchanged).distinctBy{it.path}.take(80)
            require(items.isNotEmpty()){"No candidates; select files or refine the search"}
            val modelCandidates=items.mapIndexed{i,item->
                if(Thread.currentThread().isInterrupted)throw InterruptedException()
                update("Preparing AI evidence "+(i+1)+"/"+items.size)
                val excerpt=try {index.localExcerpt(item.file)} catch(e:InterruptedException){throw e} catch(e:Exception){""}
                check(Recovery.unchanged(item)){"A file changed; refresh"}
                Haiku.Candidate(item.path,excerpt,item.bytes,item.modified)
            }
            val goal=if(term.isBlank()||folderScope||explicit.isNotEmpty())"Group related files to recover storage" else term
            val plan=Haiku.prepare(goal,modelCandidates)
            ui{approve(plan,items,available.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())}
        }
    }
    private fun approve(plan:Haiku.Plan,items:List<Recovery.Item>,available:Int,onGroups:((List<ReviewGroup>)->Unit)?=null) {
        val body=vertical().apply{setPadding(dp(16),dp(8),dp(16),dp(8))}
        body.addView(label(items.size.toString()+" of "+available+" candidates · "+bytes(items.sumOf{it.bytes}),14,ink,true))
        body.addView(label("Sends paths, sizes and extracted excerpts to Anthropic. Your API account is billed for this request. No files will be changed.",13,muted))
        val detail=TextView(this).apply{text=plan.payload;setTextIsSelectable(true);textSize=11f;visibility=View.GONE}
        body.addView(button("Inspect exact request",false){detail.visibility=if(detail.visibility==View.GONE)View.VISIBLE else View.GONE})
        body.addView(detail)
        val sc=ScrollView(this).apply{addView(body)}
        AlertDialog.Builder(this).setTitle("Organize with Haiku").setView(sc).setNegativeButton("Cancel",null)
            .setPositiveButton("Run AI"){_,_->
                runTask("Claude · preparing request") {
                    check(granted()&&items.all(Recovery::unchanged)){"Files changed; rescan"}
                    val key=keys.read() ?: error("Set up your API key")
                    ui{taskEngine="Claude · AI request in progress";taskUsesAi=true;refreshWork()}
                    val response=Haiku.execute(plan,key)
                    check(granted())
                    val groups=response.groups.map{g->ReviewGroup(g.title,g.reason,g.refs.map{items[it-1]},ai=true)}.sortedByDescending{g->g.members.sumOf{it.bytes}}
                    ui{
                        status.text="Haiku · "+response.elapsedMs+" ms · "+response.usage
                        if(onGroups!=null)onGroups(groups) else {
                            aiGroups=groups;openedGroup=null;groupDetail=items.size.toString()+" of "+available+" candidates · ranked by logical bytes · AI suggestions, not deletion decisions";page="Groups";limit=80;render()
                        }
                    }
                }
            }.show()
    }
    private fun preferences() {
        val layout=vertical().apply{setPadding(dp(18),dp(12),dp(18),dp(12))}
        val pkg=packageManager.getPackageInfo(packageName,0)
        layout.addView(label("Build "+pkg.versionName+" · "+pkg.longVersionCode,13,ink,true))
        layout.addView(label(packageName,11,muted))
        layout.addView(label("Claude Haiku 5.5",18,ink,true))
        layout.addView(label(if(keys.configured())"API key saved in Android Keystore-protected storage." else "Enter your Anthropic API key to enable intelligent grouping.",13,muted))
        val input=EditText(this).apply{hint=if(keys.configured())"Replace API key (optional)" else "Anthropic API key";inputType=InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD;setSingleLine(true);isSaveEnabled=false}
        layout.addView(input)
        layout.addView(label("Requests are approved before file excerpts leave the device. API usage is billed by Anthropic.",12,muted))
        layout.addView(button("Open Anthropic console",false){startActivity(Intent(Intent.ACTION_VIEW,Uri.parse("https://platform.claude.com/settings/keys")))})
        val dialog=AlertDialog.Builder(this).setTitle("AI & settings").setView(layout).setNegativeButton("Close",null).setPositiveButton("Save",null).create()
        layout.addView(button("Index next content batch",false){dialog.dismiss();indexBatch()})
        layout.addView(button("Index diagnostics",false){dialog.dismiss();startActivity(Intent(this,MainActivity::class.java))})
        CrashReport.last(this)?.let{report->layout.addView(button("Copy last crash report",false){
            (getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager).setPrimaryClip(ClipData.newPlainText("File Manager crash",report))
            Toast.makeText(this,"Crash report copied",Toast.LENGTH_SHORT).show()
        })}
        if(keys.configured())layout.addView(button("Remove saved key",false){try{keys.clear();dialog.dismiss();render()}catch(e:Exception){status.text="Unable to clear key"}})
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener{
            if(busy){input.error="Finish the active task before changing credentials";return@setOnClickListener}
            try {
                if(input.text.isNotBlank()){val key=input.text.toString().trim();keys.save(key);check(keys.read()==key){"Saved key could not be read"}}
                else require(keys.configured()){"Enter an API key"}
                input.text.clear();dialog.dismiss();status.text="API key saved · not yet tested against Anthropic";render()
            }catch(e:Exception){input.error=e.message ?: "Could not save key"}
        }
    }
    private fun selectResults()=selectListed()
    private fun selectListed(){
        val shown=visibleHits().map{it.item}
        val all=listEntries.mapNotNull{(it as? ListEntry.Entry)?.match?.item}
        AlertDialog.Builder(this).setTitle("Select files")
            .setItems(arrayOf("Select visible ("+shown.size+")","Select listed ("+all.size+")","Clear selection")){_,i->
                when(i){0->shown.forEach{selected[it.path]=it};1->all.forEach{selected[it.path]=it};else->selected.clear()}
                render(false)
            }.show()
    }
    private fun analyzeCleanup(){
        if(busy||!allowed())return
        page="Cleanup";openedGroup=null;limit=80;render()
        runTask("Local · ranking storage opportunities"){
            val snapshot=files.snapshot()
            val ranked=Cleanup.rank(snapshot.items)
            val summary=files.summary()
            ui{
                cleanupGroups=ranked
                // A fresh catalog may replace files. Retain only still-matching evidence.
                val groupsByName=ranked.associateBy{it.title}
                cleanupReviews.entries.removeAll{(name,review)->
                    val current=groupsByName[name]?.members?.mapTo(HashSet(),::reviewKey)
                    current==null||!current.containsAll(review.reviewed)
                }
                cleanupCoverage=snapshot.items.size.toString()+" cataloged files evaluated · "+summary.pending+" directories pending · "+summary.provisional+" provisional · "+summary.skipped+" skipped"
                if(page=="Cleanup")render(false)
                status.text="Cleanup analysis complete for current catalog"
            }
        }
    }
    private fun cleanupPage(){
        row("Refresh analysis" to {analyzeCleanup()},"Exact duplicates" to {scanCopies()})
        section("Potential offload opportunities",cleanupCoverage)
        content.addView(label("Ranked by logical file size. These are review candidates, not proven disposable files or guaranteed free space. Exact duplicates are separate and may overlap.",12,muted))
        if(duplicates!=null)content.addView(label(bytes(duplicates!!.groups.sumOf{it.potentialBytes})+" duplicate-copy potential (not added to totals)",13,ink,true))
        if(cleanupGroups.isEmpty())message("No recommendations yet","Analyze the current catalog. Discovery can continue independently.")
        cleanupGroups.take(limit).forEach{g->groupCard(ReviewGroup(g.title,g.reason,g.members,cleanup=true))}
        if(cleanupGroups.size>limit)row("Show more" to {limit+=80;render(false)})
    }
    private fun analyzeGroup(g:ReviewGroup){
        if(busy||!granted())return
        if(!keys.configured()){preferences();return}
        val previous=cleanupReviews[g.name]
        runTask("Local · preparing cleanup evidence"){
            val items=g.members.asSequence().filter{reviewKey(it) !in previous?.reviewed.orEmpty()}.filter(Recovery::unchanged).take(80).toList()
            require(items.isNotEmpty()){"No unreviewed current candidates; refresh cleanup analysis if files changed"}
            val candidates=items.mapIndexed{i,item->
                update("Preparing cleanup evidence "+(i+1)+"/"+items.size)
                val excerpt=try{index.localExcerpt(item.file)}catch(e:InterruptedException){throw e}catch(e:Exception){""}
                check(Recovery.unchanged(item)){"File changed; refresh"}
                Haiku.Candidate(item.path,excerpt,item.bytes,item.modified)
            }
            val plan=Haiku.prepare("Analyze cleanup group "+g.name+". Identify related projects, likely archival candidates and files needing review. Distinguish evidence from uncertainty. Never assume backup, non-use or safe deletion.",candidates)
            ui{approve(plan,items,g.members.size){groups->
                val prior=cleanupReviews[g.name]
                cleanupReviews[g.name]=CleanupReview(prior?.reviewed.orEmpty()+items.map(::reviewKey),prior?.groups.orEmpty()+groups)
                page="Cleanup";openedGroup=g;groupParent=null;limit=80;render(false)
            }}
        }
    }
    private fun driveAuthRequest()=com.google.android.gms.auth.api.identity.AuthorizationRequest.builder()
        .setRequestedScopes(listOf(com.google.android.gms.common.api.Scope(DriveOffload.SCOPE))).build()
    private fun describeAuthFailure(error:Exception):String {
        val api=error as? com.google.android.gms.common.api.ApiException
        return when(api?.statusCode){
            com.google.android.gms.common.api.CommonStatusCodes.DEVELOPER_ERROR ->
                "Google OAuth misconfigured (DEVELOPER_ERROR): verify package name and APK signing SHA-1 in Google Cloud Console."
            com.google.android.gms.common.api.CommonStatusCodes.NETWORK_ERROR ->
                "Google authorization failed: network unavailable."
            com.google.android.gms.common.api.CommonStatusCodes.SIGN_IN_REQUIRED ->
                "Google sign-in required on this device."
            com.google.android.gms.common.api.CommonStatusCodes.CANCELED ->
                "Drive authorization cancelled."
            com.google.android.gms.common.api.CommonStatusCodes.SERVICE_DISABLED,
            com.google.android.gms.common.api.CommonStatusCodes.SERVICE_VERSION_UPDATE_REQUIRED ->
                "Google Play Services unavailable or needs update."
            else -> "Google authorization failed"+(if(api!=null)" (code "+api.statusCode+")" else "")+". Check OAuth registration and account access."
        }
    }
    private fun refreshDriveTokenSync():String? {
        return try {
            val result=com.google.android.gms.tasks.Tasks.await(
                com.google.android.gms.auth.api.identity.Identity.getAuthorizationClient(this).authorize(driveAuthRequest()),
                20,java.util.concurrent.TimeUnit.SECONDS
            )
            if(result.hasResolution()) null
            else result.accessToken?.takeIf{it.isNotBlank() && (result.grantedScopes.isEmpty() || DriveOffload.SCOPE in result.grantedScopes)}
        }catch(_:Exception){null}
    }
    private fun driveAuthorize(next:(String)->Unit){
        if(!allowed())return
        if(busy){status.text="Finish or stop the active task first";Toast.makeText(this,"Task active",Toast.LENGTH_SHORT).show();return}
        if(driveContinuation!=null){status.text="Google authorization already in progress";return}
        driveContinuation=next
        status.text="Connecting to Google Drive…"
        try{
            com.google.android.gms.auth.api.identity.Identity.getAuthorizationClient(this).authorize(driveAuthRequest())
                .addOnSuccessListener(this){result->
                    if(result.hasResolution()){
                        val sender=result.pendingIntent?.intentSender
                        if(sender==null){driveContinuation=null;status.text="Google authorization resolution unavailable"}
                        else try{startIntentSenderForResult(sender,971,null,0,0,0)}
                        catch(e:Exception){driveContinuation=null;status.text="Google authorization could not open: "+(e.message ?: e.javaClass.simpleName)}
                    }else acceptDrive(result.accessToken,result.grantedScopes)
                }.addOnFailureListener(this){e->driveContinuation=null;status.text=describeAuthFailure(e)}
        }catch(e:Exception){driveContinuation=null;status.text="Google authorization unavailable: "+(e.message ?: e.javaClass.simpleName)}
    }
    private fun acceptDrive(token:String?,grantedScopes:List<String> = emptyList()){
        val next=driveContinuation;driveContinuation=null
        if(token.isNullOrBlank()||next==null){status.text="Drive authorization cancelled or unavailable";return}
        if(grantedScopes.isNotEmpty() && DriveOffload.SCOPE !in grantedScopes){
            status.text="Drive permission (drive.file) was not granted";return
        }
        next(token)
    }
    override fun onActivityResult(requestCode:Int,resultCode:Int,data:Intent?){
        super.onActivityResult(requestCode,resultCode,data)
        if(requestCode!=971)return
        if(resultCode!=RESULT_OK){driveContinuation=null;status.text="Drive authorization cancelled";return}
        try{
            val auth=com.google.android.gms.auth.api.identity.Identity.getAuthorizationClient(this).getAuthorizationResultFromIntent(data)
            acceptDrive(auth.accessToken,auth.grantedScopes)
        }catch(e:Exception){driveContinuation=null;status.text=describeAuthFailure(e)}
    }
    private fun loadLocalReceipts(reconcile:Boolean){
        browseWorker.submit{
            try{
                if(reconcile)offloadJournal.reconcileInterrupted()
                val saved=offloadJournal.allReceipts()
                ui{
                    receipts=saved
                    if(page=="Home"||page=="Drive")render(false)
                }
            }catch(_:Exception){}
        }
    }
    private fun openDrivePage(){
        page="Drive";openedGroup=null;groupParent=null;limit=80
        render()
        loadLocalReceipts(reconcile=false)
    }
    private fun preflightForDrive(items:List<Recovery.Item>):Triple<List<Recovery.Item>,List<String>,Int>{
        val valid=ArrayList<Recovery.Item>()
        val rejected=ArrayList<String>()
        var rounded=0
        for(item in items.distinctBy{it.path}){
            if(Thread.currentThread().isInterrupted)throw InterruptedException()
            try{
                val current=FileActions.currentSource(storageRoot(),item)
                if(current.bytes==item.bytes&&current.modified==item.modified)valid.add(current)
                else if(current.bytes==item.bytes&&item.modified>0L&&item.modified%1000L==0L&&current.modified/1000L==item.modified/1000L&&files.isProvisional(item)){
                    valid.add(current);rounded++
                }else rejected.add(item.path+" · File changed; refresh and select again")
            }catch(e:InterruptedException){throw e}
            catch(e:Exception){rejected.add(item.path+" · "+(e.message ?: e.javaClass.simpleName))}
        }
        return Triple(valid,rejected,rounded)
    }
    private fun startOffload(items:List<Recovery.Item>){
        if(!mutationReady()||items.isEmpty())return
        runTask("Local · checking files for Drive offload"){
            val (valid,rejected,rounded)=preflightForDrive(items)
            ui{
                if(!granted())return@ui
                val body=vertical().apply{setPadding(dp(16),dp(8),dp(16),dp(8))}
                body.addView(label(valid.size.toString()+" eligible files · "+bytes(valid.sumOf{it.bytes}),15,ink,true))
                body.addView(label("Files are copied to your selected Google account's My Drive with original relative paths recorded in descriptions. Transfers are saved so interrupted batches can resume. Originals remain local until a separate verified removal review.",13,muted))
                if(rounded>0)body.addView(label(rounded.toString()+" provisional timestamps refreshed from storage.",12,muted))
                if(rejected.isNotEmpty()){
                    body.addView(label(rejected.size.toString()+" changed or unavailable files excluded:",13,danger,true).apply{setPadding(0,dp(8),0,dp(4))})
                    body.addView(label(rejected.take(30).joinToString("\n")+(if(rejected.size>30)"\n…and "+(rejected.size-30)+" more" else ""),12,muted))
                }
                val builder=AlertDialog.Builder(this).setTitle("Copy to Google Drive").setView(ScrollView(this).apply{addView(body)}).setNegativeButton("Cancel",null)
                if(valid.isNotEmpty())builder.setPositiveButton("Connect Google Drive"){_,_->driveAuthorize{token->confirmDriveAccount(token,valid)}}
                else builder.setPositiveButton("OK",null)
                builder.show()
            }
        }
    }
    private fun driveMirrorPref():Boolean=getSharedPreferences("drive_prefs",MODE_PRIVATE).getBoolean("mirror_folders",true)
    private fun setDriveMirrorPref(mirror:Boolean){getSharedPreferences("drive_prefs",MODE_PRIVATE).edit().putBoolean("mirror_folders",mirror).apply()}
    private fun requestNotificationPermissionIfNeeded(){
        if(notifPermissionAsked)return
        if(checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)!=android.content.pm.PackageManager.PERMISSION_GRANTED){
            notifPermissionAsked=true
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS),972)
        }
    }
    private fun onDriveServiceState(next:DriveTransferService.ProgressState){
        if(isDestroyed||isFinishing)return
        val prevRunning=driveTransferState.running
        driveTransferState=next
        next.lastAccount?.let{driveAccount=it}
        if(next.running){
            val detail=if(next.itemTotal>0L){
                "Drive "+next.currentIndex+"/"+next.totalItems+" · "+next.currentFileName+" · "+bytes(next.itemSent)+"/"+bytes(next.itemTotal)+" (batch "+next.batchPercent+"%)"
            }else{
                "Drive "+next.currentIndex+"/"+next.totalItems+" · "+next.stage
            }
            status.text=detail
            refreshWork()
            if(page=="Drive"||page=="Home")render(false)
        }else if(prevRunning || next.resultSequence>handledDriveResultSeq){
            val showDialog=next.resultSequence>handledDriveResultSeq && next.lastResult!=null
            handledDriveResultSeq=next.resultSequence
            status.text=next.stage
            refreshWork()
            loadLocalReceipts(reconcile=false)
            if(showDialog){
                val result=next.lastResult!!
                val accountEmail=next.accountEmail
                val remaining=(result.total-result.verified).coerceAtLeast(0)
                val report=buildString{
                    append(next.stage).append('\n')
                    if(accountEmail.isNotBlank())append("Account: ").append(accountEmail).append('\n')
                    if(remaining>0)append("Remaining in queue: ").append(remaining).append(" (use Resume pending on Drive transfers)\n")
                    if(result.blocker!=null)append("\nStopped early: ").append(result.blocker).append('\n')
                    if(next.lastExtraNotes.isNotEmpty()){
                        append("\nSkipped before upload:\n")
                        append(next.lastExtraNotes.take(30).joinToString("\n"))
                        if(next.lastExtraNotes.size>30)append("\nAdditional skipped: ").append(next.lastExtraNotes.size-30)
                        append('\n')
                    }
                    if(result.failures.isNotEmpty()){
                        append("\nFailed files:\n")
                        append(result.failures.take(100).joinToString("\n"){it.path+" · "+it.message})
                        if(result.failures.size>100)append("\nAdditional failures: ").append(result.failures.size-100)
                    }
                }
                val details=TextView(this).apply{text=report;setTextIsSelectable(true);setPadding(dp(16),dp(8),dp(16),dp(8))}
                AlertDialog.Builder(this).setTitle("Drive upload results").setView(ScrollView(this).apply{addView(details)}).setPositiveButton("Done",null).show()
            }
        }
    }
    private fun confirmDriveAccount(token:String,items:List<Recovery.Item>){
        runTask("Google Drive · checking account & quota"){
            val client=DriveOffload(token,offloadJournal,tokenRefresher={refreshDriveTokenSync()})
            activeDriveClient=client
            try{
                val account=client.account()
                offloadJournal.saveAccount(account)
                val existing=offloadJournal.receipts(account.id).associateBy{Triple(it.path,it.bytes,it.modified)}
                val resumableCount=items.count{val e=existing[Triple(it.path,it.bytes,it.modified)]; e!=null && e.isPending && e.bytesUploaded>0L}
                val alreadyVerified=items.count{val e=existing[Triple(it.path,it.bytes,it.modified)]; e!=null && e.isReadyForRemoval}
                val batchBytes=items.sumOf{it.bytes}
                ui{
                    driveAccount=account
                    val msg=buildString{
                        append(items.size).append(" files · ").append(bytes(batchBytes)).append('\n')
                        account.quotaAvailable?.let{avail->
                            append("Drive space available: ").append(bytes(avail))
                            if(batchBytes>avail)append(" (WARNING: batch exceeds available Drive quota)")
                            append('\n')
                        }
                        if(resumableCount>0)append(resumableCount).append(" file(s) have saved upload progress and will resume.\n")
                        if(alreadyVerified>0)append(alreadyVerified).append(" file(s) already have verified receipts and will be re-checked.\n")
                        append("Uploads continue in the background with a progress notification. Originals remain local until separately reviewed and re-verified.")
                    }
                    val body=vertical().apply{setPadding(dp(16),dp(8),dp(16),dp(4))}
                    body.addView(label(msg,13,muted))
                    val mirrorBox=CheckBox(this).apply{
                        text="Organize under Drive folder '${DriveOffload.OFFLOAD_ROOT_FOLDER}' (mirror subfolders)"
                        isChecked=driveMirrorPref()
                        setTextColor(ink)
                        buttonTintList=ColorStateList.valueOf(accent)
                        setPadding(0,dp(10),0,dp(4))
                    }
                    body.addView(mirrorBox)
                    AlertDialog.Builder(this).setTitle("Upload to "+account.email)
                        .setView(ScrollView(this).apply{addView(body)})
                        .setNegativeButton("Cancel",null).setPositiveButton("Upload"){_,_->
                            val mirror=mirrorBox.isChecked
                            setDriveMirrorPref(mirror)
                            uploadDrive(token,account,items,mirror)
                        }.show()
                }
            }finally{activeDriveClient=null}
        }
    }
    private fun uploadDrive(token:String,account:DriveOffload.Account,items:List<Recovery.Item>,mirrorFolders:Boolean=driveMirrorPref(),extraNotes:List<String> = emptyList()){
        if(DriveTransferService.isRunning()){
            status.text="A Drive transfer is already running"
            openDrivePage()
            return
        }
        if(!inForeground || isFinishing || isDestroyed){
            status.text="Return to File Manager and tap Resume to start Google Drive upload"
            return
        }
        requestNotificationPermissionIfNeeded()
        val started=DriveTransferService.startBatch(
            this,
            DriveTransferService.JobRequest(
                token=token,
                account=account,
                root=storageRoot().canonicalFile,
                items=items,
                mirrorFolders=mirrorFolders,
                extraNotes=extraNotes,
                tokenRefresher={refreshDriveTokenSync()}
            )
        )
        if(!started){
            status.text=DriveTransferService.lastStartError ?: "A Drive transfer is already running"
        }
        openDrivePage()
    }
    private fun resumePendingEntries(entries:List<OffloadJournal.Entry>){
        if(DriveTransferService.isRunning()){status.text="Drive transfer already in progress";openDrivePage();return}
        val pending=entries.filter{it.isPending}
        if(pending.isEmpty()){status.text="No pending transfers to resume";return}
        if(!mutationReady())return
        driveAuthorize{token->
            runTask("Google Drive · preparing resume batch"){
                val client=DriveOffload(token,offloadJournal,tokenRefresher={refreshDriveTokenSync()})
                activeDriveClient=client
                try{
                    val account=client.account()
                    offloadJournal.saveAccount(account)
                    val matching=pending.filter{it.account==account.id}
                    require(matching.isNotEmpty()){"Pending transfers belong to a different Google account; switch account or start a new offload"}
                    val base=storageRoot().canonicalFile
                    val items=matching.map{Recovery.Item(File(base,it.path),it.path,it.bytes,it.modified)}
                    val (valid,rejected,_)=preflightForDrive(items)
                    for(entry in matching){
                        val err=rejected.firstOrNull{it.startsWith(entry.path+" · ")}
                        if(err!=null){
                            offloadJournal.save(entry.copy(status=OffloadJournal.Status.FAILED,lastError=err.substringAfter(" · "),updatedAt=System.currentTimeMillis()))
                        }
                    }
                    val updated=offloadJournal.allReceipts()
                    ui{
                        driveAccount=account;receipts=updated
                        if(valid.isEmpty()){
                            render(false)
                            status.text="No unchanged local files available to resume"
                            AlertDialog.Builder(this).setTitle("Cannot resume").setMessage(rejected.take(20).joinToString("\n")).setPositiveButton("OK",null).show()
                        }else{
                            uploadDrive(token,account,valid,driveMirrorPref(),rejected)
                        }
                    }
                }finally{activeDriveClient=null}
            }
        }
    }
    private fun showDriveReceipts(){
        driveAuthorize{token->
            runTask("Google Drive · checking account"){
                val client=DriveOffload(token,offloadJournal,tokenRefresher={refreshDriveTokenSync()})
                activeDriveClient=client
                try{
                    val account=client.account()
                    offloadJournal.saveAccount(account)
                    val saved=offloadJournal.allReceipts()
                    ui{
                        driveAccount=account;receipts=saved;page="Drive";limit=80;render()
                        val avail=account.quotaAvailable?.let{" · "+bytes(it)+" Drive free"} ?: ""
                        status.text="Connected as "+account.email+avail
                    }
                }finally{activeDriveClient=null}
            }
        }
    }
    private fun drivePage(){
        val live=driveTransferState
        if(live.running){
            val liveCard=card()
            liveCard.background=round(raised,12,accent)
            liveCard.addView(label("Uploading to Google Drive · "+live.batchPercent+"%",15,accent,true))
            val sub=if(live.itemTotal>0L){
                "File "+live.currentIndex+"/"+live.totalItems+" · "+live.currentFileName+" ("+bytes(live.itemSent)+" / "+bytes(live.itemTotal)+")"
            }else{
                "File "+live.currentIndex+"/"+live.totalItems+" · "+live.stage
            }
            liveCard.addView(label(sub,12,ink).apply{setPadding(0,dp(4),0,dp(6))})
            val bar=ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal).apply{
                max=100;progress=live.batchPercent
                progressTintList=ColorStateList.valueOf(accent);progressBackgroundTintList=ColorStateList.valueOf(line)
                contentDescription="Active Drive batch progress"
            }
            liveCard.addView(bar,LinearLayout.LayoutParams(-1,dp(8)).apply{bottomMargin=dp(8)})
            liveCard.addView(button("Pause upload",false){DriveTransferService.requestPause()})
        }
        val pending=receipts.filter{it.isPending}
        val failed=pending.filter{it.status==OffloadJournal.Status.FAILED}
        val ready=receipts.filter{it.isReadyForRemoval}
        val removedHistory=receipts.filter{it.removed}
        val summaryCard=card()
        summaryCard.addView(label("Transfer summary",15,ink,true))
        val accountLine=driveAccount?.let{a->"Connected: "+a.email+(a.quotaAvailable?.let{" · "+bytes(it)+" Drive free"} ?: "")}
            ?: receipts.firstOrNull{it.accountEmail.isNotBlank()}?.let{"Saved account: "+it.accountEmail}
            ?: "Not connected · saved transfers load locally"
        summaryCard.addView(label(accountLine,12,muted).apply{setPadding(0,dp(3),0,dp(6))})
        summaryCard.addView(label(
            pending.size.toString()+" pending ("+bytes(pending.sumOf{it.bytes})+") · "+
                failed.size+" failed · "+
                ready.size+" verified ("+bytes(ready.sumOf{it.bytes})+") · "+
                removedHistory.size+" removed",
            12,ink
        ))
        summaryCard.addView(label("Uploads run in the background and never delete local originals. Local removal requires explicit approval and fresh Drive + SHA-256 verification.",11,muted).apply{setPadding(0,dp(5),0,0)})

        val topActions=mutableListOf<Pair<String,()->Unit>>()
        if(!live.running&&pending.isNotEmpty())topActions.add("Resume pending ("+pending.size+")" to {resumePendingEntries(pending)})
        if(!live.running&&ready.isNotEmpty())topActions.add("Review removals ("+ready.size+")" to {confirmDriveRemoval(ready)})
        if(topActions.isNotEmpty())row(*topActions.toTypedArray(),primary=true)

        val secondary=mutableListOf<Pair<String,()->Unit>>("Connect / refresh" to {showDriveReceipts()})
        if(removedHistory.isNotEmpty())secondary.add("Clear history ("+removedHistory.size+")" to {
            AlertDialog.Builder(this).setTitle("Clear removed history")
                .setMessage("Remove "+removedHistory.size+" already-deleted history entries from this list? Files on Google Drive are not affected.")
                .setNegativeButton("Cancel",null).setPositiveButton("Clear"){_,_->
                    browseWorker.submit{offloadJournal.clearRemoved();loadLocalReceipts(false)}
                }.show()
        })
        row(*secondary.toTypedArray())

        if(receipts.isEmpty()&&!live.running){
            message("No Drive transfers yet","Select files from Files, Search, Largest, or Cleanup, then open More ▾ → Verified Google Drive offload…")
            return
        }
        section("Transfers ("+receipts.size+")")
        receipts.take(limit).forEach{entry->
            val c=card()
            c.addView(label(entry.path,14,ink,true))
            val stateColor=when{
                entry.removed->muted
                entry.verified->accent
                entry.status==OffloadJournal.Status.FAILED->danger
                else->ink
            }
            val stateText=when{
                entry.removed->"Verified on Drive · local original removed"
                entry.verified->"SHA-256 verified · local original kept"
                entry.status==OffloadJournal.Status.FAILED->"Failed"+(if(entry.bytesUploaded>0L)" · "+bytes(entry.bytesUploaded)+"/"+bytes(entry.bytes)+" uploaded" else "")
                entry.status==OffloadJournal.Status.QUEUED->"Queued"+(if(entry.bytesUploaded>0L)" · "+bytes(entry.bytesUploaded)+"/"+bytes(entry.bytes) else "")
                else->"Paused"+(if(entry.bytesUploaded>0L)" · "+bytes(entry.bytesUploaded)+"/"+bytes(entry.bytes)+" uploaded" else "")
            }
            val metaLine=bytes(entry.bytes)+" · "+stateText+(if(entry.accountEmail.isNotBlank())" · "+entry.accountEmail else "")
            c.addView(label(metaLine,12,stateColor).apply{setPadding(0,dp(3),0,dp(3))})
            if(entry.isPending && entry.bytes>0L && entry.bytesUploaded>0L){
                val bar=ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal).apply{
                    max=1000;progress=((entry.bytesUploaded.toDouble()/entry.bytes)*1000).toInt().coerceIn(0,1000)
                    progressTintList=ColorStateList.valueOf(accent);progressBackgroundTintList=ColorStateList.valueOf(line)
                    contentDescription="Upload progress"
                }
                c.addView(bar,LinearLayout.LayoutParams(-1,dp(6)).apply{topMargin=dp(3);bottomMargin=dp(4)})
            }
            if(entry.lastError.isNotBlank()&&!entry.verified&&!entry.removed){
                c.addView(label(entry.lastError,11,if(entry.status==OffloadJournal.Status.FAILED)danger else muted).apply{setPadding(0,0,0,dp(4))})
            }
            val btnRow=horizontal().apply{setPadding(0,dp(4),0,0)}
            fun addCardBtn(text:String,primary:Boolean=false,dangerText:Boolean=false,action:()->Unit){
                val b=button(text,primary){action()}
                if(dangerText&&!primary)b.setTextColor(danger)
                btnRow.addView(b,LinearLayout.LayoutParams(0,dp(44),1f).apply{if(btnRow.childCount>0)marginStart=dp(6)})
            }
            if(entry.verified){
                addCardBtn("Open Drive copy"){try{startActivity(Intent(Intent.ACTION_VIEW,Uri.parse("https://drive.google.com/open?id="+Uri.encode(entry.remote))))}catch(e:Exception){status.text="Unable to open Drive copy"}}
                if(!entry.removed)addCardBtn("Remove local",dangerText=true){confirmDriveRemoval(listOf(entry))}
            }else if(!entry.removed){
                if(!live.running){
                    addCardBtn("Resume",primary=true){resumePendingEntries(listOf(entry))}
                    addCardBtn("Remove from queue"){
                        if(DriveTransferService.isRunning()){
                            status.text="Pause the active Drive transfer before editing the queue"
                        }else{
                            browseWorker.submit{offloadJournal.removePending(entry);loadLocalReceipts(false)}
                        }
                    }
                }else{
                    c.addView(label("Pause active batch to edit queue",11,muted).apply{setPadding(0,dp(4),0,0)})
                }
            }
            if(btnRow.childCount>0)c.addView(btnRow)
        }
        if(receipts.size>limit)row("Show more" to {limit+=80;render(false)})
    }
    private fun confirmDriveRemoval(entries:List<OffloadJournal.Entry>){
        if(!mutationReady())return
        val eligible=entries.filter{it.isReadyForRemoval}
        if(eligible.isEmpty()){status.text="No verified copies awaiting local removal";return}
        val body=TextView(this).apply{
            text="Permanently delete the following local originals ONLY AFTER fresh Google Drive metadata (ownership, download access, not trashed, size, SHA-256) and local SHA-256 checks pass again.\n\n"+
                eligible.take(100).joinToString("\n"){it.path+" · "+bytes(it.bytes)}+
                (if(eligible.size>100)"\n…and "+(eligible.size-100)+" more" else "")
            setTextIsSelectable(true);setPadding(dp(16),dp(12),dp(16),dp(12))
        }
        AlertDialog.Builder(this).setTitle("Review "+eligible.size+" local removals · "+bytes(eligible.sumOf{it.bytes}))
            .setView(ScrollView(this).apply{addView(body)}).setNegativeButton("Cancel",null)
            .setPositiveButton("Verify & delete local"){_,_->driveAuthorize{token->removeDrive(token,eligible)}}.show()
    }
    private fun removeDrive(token:String,entries:List<OffloadJournal.Entry>){
        runTask("Google Drive · reverifying before local removal"){
            val client=DriveOffload(token,offloadJournal,tokenRefresher={refreshDriveTokenSync()})
            activeDriveClient=client
            try{
                val account=client.account()
                offloadJournal.saveAccount(account)
                val matching=entries.filter{it.account==account.id}
                require(matching.isNotEmpty()){"Connected as "+account.email+", which does not match these receipts; no originals removed"}
                val skippedAccount=entries.size-matching.size
                val removed=HashSet<String>();val errors=ArrayList<String>();var logical=0L;var attempted=0
                if(skippedAccount>0)errors.add(skippedAccount.toString()+" receipt(s) belong to another Google account and were skipped.")
                for(entry in matching){
                    if(Thread.currentThread().isInterrupted||!granted())break
                    attempted++
                    update("Rechecking "+attempted+"/"+matching.size+" · "+entry.path)
                    try{
                        val base=storageRoot().canonicalFile
                        val item=Recovery.Item(File(base,entry.path),entry.path,entry.bytes,entry.modified)
                        val change=client.removeVerified(base,account,item,entry)
                        removed.add(entry.path);logical+=entry.bytes
                        val interrupted=Thread.interrupted()
                        try{
                            try{offloadJournal.save(entry.copy(removed=true,status=OffloadJournal.Status.REMOVED,lastError="",updatedAt=System.currentTimeMillis()))}
                            finally{files.recordChange(change)}
                        }finally{if(interrupted)Thread.currentThread().interrupt()}
                        android.media.MediaScannerConnection.scanFile(this,arrayOf(item.file.absolutePath),null,null)
                    }catch(_:InterruptedException){break}
                    catch(e:Exception){
                        val detail=if(entry.path in removed)"Removed locally; receipt or catalog reconciliation failed"
                        else (e.message ?: "Verification failed; original retained").take(220)
                        errors.add(entry.path+" · "+detail)
                        if(e is DriveOffload.DriveException && e.stopsBatch)break
                    }
                }
                Thread.interrupted()
                val saved=offloadJournal.allReceipts()
                ui{
                    driveAccount=account
                    cancelSearch()
                    removed.forEach{selected.remove(it)}
                    localHits=localHits.filterNot{it.item.path in removed};contentMatches=contentMatches.filterNot{it.item.path in removed}
                    aiGroups=emptyList();cleanupGroups=emptyList();cleanupReviews.clear();openedGroup=null;duplicates=null
                    receipts=saved
                    invalidateBrowse();refreshCatalogView()
                    if(removed.isNotEmpty()&&!analyzing)scan(errors.isNotEmpty())
                    status.text=removed.size.toString()+" local files removed · "+bytes(logical)+" logical bytes"
                    render(false)
                    val report=buildString{
                        append(status.text).append('\n')
                        append("Account: ").append(account.email).append('\n')
                        val notAttempted=matching.size-attempted
                        if(notAttempted>0)append("Not attempted: ").append(notAttempted).append('\n')
                        if(errors.isNotEmpty()){
                            append("\nRetained / warnings:\n")
                            append(errors.take(100).joinToString("\n"))
                            if(errors.size>100)append("\nAdditional warnings: ").append(errors.size-100)
                        }
                    }
                    val body=TextView(this).apply{text=report;setTextIsSelectable(true);setPadding(dp(16),dp(8),dp(16),dp(8))}
                    AlertDialog.Builder(this).setTitle("Verified offload result").setView(ScrollView(this).apply{addView(body)}).setPositiveButton("Done",null).show()
                }
            }finally{activeDriveClient=null}
        }
    }
    private fun selectionActions() {
        if(!mutationReady()||selected.isEmpty())return
        val items=selected.values.toList()
        AlertDialog.Builder(this).setTitle(items.size.toString()+" files · "+bytes(items.sumOf{it.bytes}))
            .setItems(arrayOf("Move to folder…","Verified Google Drive offload…","Share copies")){_,i->
                when(i){
                    0->pickScope(folder,"Move to"){destination->confirmMutation(items,destination)}
                    1->startOffload(items)
                    2->share(items)
                }
            }.show()
    }
    private fun mutationReady():Boolean {
        if(!allowed())return false
        if(busy){status.text="Another file task is active. Stop it or let it finish before moving or deleting.";Toast.makeText(this,"File task active",Toast.LENGTH_SHORT).show();return false}
        return true
    }
    private fun confirmMutation(items:List<Recovery.Item>,destination:String?) {
        if(!mutationReady()||items.isEmpty())return
        val requested=items.distinctBy{it.path}
        // Inspect the actual selected paths before showing the one destructive confirmation.
        runTask("Local · checking selected files"){
            val valid=ArrayList<Recovery.Item>()
            val rejected=ArrayList<String>()
            var rounded=0
            for(item in requested){
                if(Thread.currentThread().isInterrupted)throw InterruptedException()
                try{
                    val current=FileActions.currentSource(storageRoot(),item)
                    if(current.bytes==item.bytes&&current.modified==item.modified)valid.add(current)
                    else if(current.bytes==item.bytes&&item.modified>0L&&item.modified%1000L==0L&&current.modified/1000L==item.modified/1000L&&files.isProvisional(item)){
                        valid.add(current);rounded++
                    }else rejected.add(item.path+" · File changed; refresh and select again")
                }catch(e:InterruptedException){throw e}
                catch(e:Exception){rejected.add(item.path+" · "+(e.message ?: e.javaClass.simpleName))}
            }
            ui{if(granted())showMutationReview(valid,rejected,rounded,destination)}
        }
    }
    private fun showMutationReview(items:List<Recovery.Item>,rejected:List<String>,rounded:Int,destination:String?) {
        val deleting=destination==null
        val body=vertical().apply{setPadding(dp(16),dp(8),dp(16),dp(8))}
        body.addView(label(items.size.toString()+" eligible files · "+bytes(items.sumOf{it.bytes})+" logical size",15,ink,true))
        body.addView(label(if(deleting)"Permanently delete these files? This cannot be undone. Verify any needed backups." else "Move to "+(if(destination!!.isEmpty())"Internal storage" else "/"+destination)+". Existing files are not replaced. This does not free space on the same volume.",13,muted))
        if(rounded>0)body.addView(label(rounded.toString()+" provisional timestamps checked against the filesystem.",12,muted))
        if(rejected.isNotEmpty())body.addView(label(rejected.size.toString()+" unavailable or changed files excluded.",13,ink,true))
        val entries=items.map{it.path+" · "+bytes(it.bytes)}+rejected.map{"Excluded: "+it}
        val list=ListView(this).apply{
            adapter=ArrayAdapter(this@RecoveryActivity,android.R.layout.simple_list_item_1,entries)
            dividerHeight=dp(1)
            isNestedScrollingEnabled=true
        }
        body.addView(list,LinearLayout.LayoutParams(-1,dp(minOf(320,maxOf(120,resources.configuration.screenHeightDp/3)))))
        val builder=AlertDialog.Builder(this).setTitle(if(deleting)"Delete files" else "Move files").setView(body).setNegativeButton("Cancel",null)
        if(items.isNotEmpty())builder.setPositiveButton(if(deleting)"Delete permanently" else "Move"){_,_->mutate(items,destination)}
        else builder.setPositiveButton("OK",null)
        builder.show()
    }
    private fun mutate(items:List<Recovery.Item>,destination:String?) {
        if(!mutationReady())return
        cancelSearch()
        runTask(if(destination==null)"Local · deleting selected files" else "Local · moving selected files") {
            val done=ArrayList<FileActions.Change>()
            val errors=ArrayList<String>()
            val catalogErrors=ArrayList<String>()
            var stopped=false;var lastProgress=0L
            for((i,item) in items.withIndex()){
                if(Thread.currentThread().isInterrupted||!granted()){stopped=true;break}
                val now=System.nanoTime()
                if(now-lastProgress>=150_000_000L){update((if(destination==null)"Deleting " else "Moving ")+(i+1)+"/"+items.size);lastProgress=now}
                val change=try {
                    if(destination==null)FileActions.delete(storageRoot(),item) else FileActions.move(storageRoot(),item,destination)
                }catch(e:InterruptedException){stopped=true;break}
                catch(e:Exception){errors.add(item.path+" · "+(e.message ?: e.javaClass.simpleName));continue}
                done.add(change)
                // A cancellation after a successful filesystem mutation must not suppress reconciliation.
                val interrupted=Thread.interrupted()
                try{files.recordChange(change)}catch(e:Exception){catalogErrors.add(item.path+" · "+(e.message ?: e.javaClass.simpleName))}
                finally{if(interrupted)Thread.currentThread().interrupt()}
            }
            done.flatMap{listOfNotNull(it.source.file.absolutePath,it.destination?.file?.absolutePath)}.chunked(200).forEach{paths->
                try{android.media.MediaScannerConnection.scanFile(this,paths.toTypedArray(),null,null)}
                catch(e:Exception){/* Direct catalog reconciliation remains authoritative. */}
            }
            val removed=done.mapTo(HashSet()){it.source.path}
            val logical=done.sumOf{it.source.bytes}
            val report=(if(destination==null)"Deleted " else "Moved ")+done.size+" of "+items.size+" files · "+bytes(logical)+" logical bytes"+
                if(stopped)" · stopped" else ""
            ui{
                if(done.isNotEmpty()){
                    cancelSearch()
                }
                removed.forEach{selected.remove(it)}
                localHits=localHits.filterNot{it.item.path in removed};contentMatches=contentMatches.filterNot{it.item.path in removed}
                aiGroups=aiGroups.map{it.copy(members=it.members.filterNot{f->f.path in removed})}.filter{it.members.isNotEmpty()}
                openedGroup=null;groupParent=null;duplicates=null;cleanupGroups=emptyList();cleanupReviews.clear();invalidateBrowse()
                status.text=report
                if(removed.isNotEmpty()&&searchTerm.isNotEmpty())searchDetail="Files changed · refresh results to re-evaluate this search"
                render(false)
                refreshCatalogView()
                if(done.isNotEmpty()&&!analyzing)scan(catalogErrors.isNotEmpty())
                val details=buildString{
                    append(report)
                    if(destination==null)append("\nActual free-space change is determined by the filesystem.")
                    if(errors.isNotEmpty())append("\n\nFailed ("+errors.size+"):\n"+errors.take(100).joinToString("\n")+(if(errors.size>100)"\nAdditional failures: "+(errors.size-100) else ""))
                    if(catalogErrors.isNotEmpty())append("\n\nCatalog refresh required ("+catalogErrors.size+"):\n"+catalogErrors.take(100).joinToString("\n")+(if(catalogErrors.size>100)"\nAdditional failures: "+(catalogErrors.size-100) else ""))
                    val remaining=items.size-done.size-errors.size
                    if(remaining>0)append("\n\nNot attempted: "+remaining)
                }
                val view=TextView(this).apply{text=details;setTextIsSelectable(true);setPadding(dp(16),dp(8),dp(16),dp(8))}
                AlertDialog.Builder(this).setTitle("File operation result").setView(ScrollView(this).apply{addView(view)}).setPositiveButton("Done",null).show()
            }
        }
    }
    private fun open(item:Recovery.Item) {
        if(!granted())return
        try {
            check(Recovery.unchanged(item)){"File changed; rescan"}
            val uri=FileProvider.getUriForFile(this,packageName+".recovery",item.file)
            val mime=android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(item.file.extension.lowercase(Locale.ROOT)) ?: "*/*"
            startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri,mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        }catch(e:Exception){status.text="Open failed: "+e.message}
    }
    private fun share(items:List<Recovery.Item>) {
        if(!granted()||items.isEmpty())return
        if(items.size>80){status.text="Select up to 80 files per share";return}
        AlertDialog.Builder(this).setTitle("Share copies / Google Drive")
            .setMessage("Share "+items.size+" files ("+bytes(items.sumOf{it.bytes})+"). The receiving app handles upload. Local originals stay intact; upload completion is not verified.")
            .setNegativeButton("Cancel",null).setPositiveButton("Choose app"){_,_->
                try {
                    check(granted()&&items.all(Recovery::unchanged)){"Files changed; rescan"}
                    val uris=ArrayList(items.map{FileProvider.getUriForFile(this,packageName+".recovery",it.file)})
                    val intent=Intent(Intent.ACTION_SEND_MULTIPLE).apply{
                        type="*/*";putParcelableArrayListExtra(Intent.EXTRA_STREAM,uris)
                        clipData=ClipData.newRawUri("Files",uris.first()).apply{uris.drop(1).forEach{addItem(ClipData.Item(it))}}
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(Intent.createChooser(intent,"Share copies"))
                }catch(e:Exception){status.text="Share failed: "+e.message}
            }.show()
    }
    private fun ui(action:()->Unit){runOnUiThread{if(!isDestroyed&&!isFinishing)action()}}
    private fun update(message:String){ui{status.text=message}}
    private fun runTask(engine:String="Local · file operation",action:()->Unit) {
        if(busy)return
        busy=true;taskEngine=engine;taskUsesAi=false;refreshWork();status.text="Working…"
        worker.execute{
            running=Thread.currentThread()
            try{action()}catch(e:InterruptedException){update("Stopped; committed index entries are retained")}
            catch(e:Exception){update("Error: "+(e.message ?: e.javaClass.simpleName))}
            finally{running=null;Thread.interrupted();ui{busy=false;taskEngine=null;taskUsesAi=false;refreshWork()}}
        }
    }
    @Deprecated("Use platform back dispatch")
    override fun onBackPressed() {
        if(openedGroup!=null){openedGroup=groupParent;groupParent=null;render();return}
        if(page=="Search"){switch("Files");return}
        if(page=="Files"&&folder.isNotEmpty()){folder=folder.substringBeforeLast('/',"");limit=80;render();return}
        if(page!="Home"){switch("Home");return}
        super.onBackPressed()
    }
    override fun onDestroy(){
        DriveTransferService.removeListener(driveTransferListener)
        stopAll();browseWorker.shutdownNow();censusWorker.shutdownNow()
        searchWorker.shutdownNow();contentSearchWorker.execute{searchIndex.dispose()};contentSearchWorker.shutdown()
        worker.execute{index.dispose();offloadJournal.close()};worker.shutdown();super.onDestroy()
    }
    companion object {
        internal fun duplicateOffloadTargets(members:List<Recovery.Item>,selectedPaths:Set<String>):List<Recovery.Item>{
            val picked=members.filter{it.path in selectedPaths}
            return if(picked.isNotEmpty()) picked else members.drop(1)
        }
    }
}
