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
    private var authFallbackItems:List<Recovery.Item> = emptyList()
    private var authPromptDelete:Boolean=true
    @Volatile private var activeDriveClient:DriveOffload?=null
    private var driveAccount:DriveOffload.Account?=null
    private var driveTransferState=DriveTransferService.state
    private var handledDriveResultSeq=DriveTransferService.state.resultSequence
    private var notifPermissionAsked=false
    private var inForeground=false
    private val driveTransferListener:(DriveTransferService.ProgressState)->Unit={state->onDriveServiceState(state)}
    private lateinit var liveDriveBanner:LinearLayout
    private lateinit var liveBannerTitle:TextView
    private lateinit var liveBannerRate:TextView
    private lateinit var liveBannerSub:TextView
    private lateinit var liveBannerBar:ProgressBar
    private var pendingPickerItems:List<Recovery.Item> = emptyList()
    private val pendingPickerUris=linkedMapOf<String,Uri>()
    private var pendingPickerIndex=0
    private var pendingPickerExtraNotes:List<String> = emptyList()
    private var pendingTreeItems:List<Recovery.Item> = emptyList()
    private var pendingTreeExtraNotes:List<String> = emptyList()
    private var largestCategory=StorageToolkit.MediaCategory.ALL
    private var indexOverview:StorageToolkit.IndexOverview?=null
    private var showIndexIssues=false
    private var safTreeUri:Uri?=null
    private var safIndexReport=""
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
        liveDriveBanner=vertical().apply{
            background=round(raised,12,accent)
            setPadding(dp(12),dp(10),dp(12),dp(10))
            visibility=View.GONE
        }
        val bannerTop=horizontal().apply{gravity=Gravity.CENTER_VERTICAL}
        bannerTop.addView(fileIcon(R.drawable.ic_cloud_outline).apply{setColorFilter(accent)},LinearLayout.LayoutParams(dp(18),dp(18)).apply{marginEnd=dp(7)})
        liveBannerTitle=label("Google Drive transfer",13,accent,true).apply{maxLines=1;ellipsize=TextUtils.TruncateAt.END}
        bannerTop.addView(liveBannerTitle,LinearLayout.LayoutParams(0,-2,1f))
        liveBannerRate=label("",11,ink,true).apply{maxLines=1}
        bannerTop.addView(liveBannerRate)
        liveDriveBanner.addView(bannerTop)
        liveBannerSub=label("",12,ink).apply{maxLines=2;ellipsize=TextUtils.TruncateAt.MIDDLE;setPadding(0,dp(3),0,dp(6))}
        liveDriveBanner.addView(liveBannerSub)
        liveBannerBar=ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal).apply{
            max=100;progress=0
            progressTintList=ColorStateList.valueOf(accent);progressBackgroundTintList=ColorStateList.valueOf(line)
            contentDescription="Google Drive transfer progress"
        }
        liveDriveBanner.addView(liveBannerBar,LinearLayout.LayoutParams(-1,dp(7)).apply{bottomMargin=dp(8)})
        val bannerActions=horizontal().apply{gravity=Gravity.CENTER_VERTICAL}
        bannerActions.addView(button("Transfer details",true){openDrivePage()},LinearLayout.LayoutParams(0,dp(40),1f))
        bannerActions.addView(button("Pause",false){DriveTransferService.requestPause()},LinearLayout.LayoutParams(0,dp(40),1f).apply{marginStart=dp(6)})
        liveDriveBanner.addView(bannerActions)
        root.addView(liveDriveBanner,LinearLayout.LayoutParams(-1,-2).apply{setMargins(dp(12),dp(6),dp(12),dp(2))})
        val statusRow=horizontal().apply { gravity=Gravity.CENTER_VERTICAL; setPadding(dp(16),dp(2),dp(12),dp(4)) }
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
        selectionBar=horizontal().apply { gravity=Gravity.CENTER_VERTICAL; setPadding(dp(10),dp(4),dp(10),dp(4)); setBackgroundColor(raised) }
        selectionLabel=label("",12,ink,true).apply{maxLines=2}
        selectionBar.addView(selectionLabel,LinearLayout.LayoutParams(0,-2,1f))
        selectionBar.addView(button("×",false){selected.clear();render(false)}.apply{contentDescription="Clear selection"},LinearLayout.LayoutParams(dp(42),dp(44)))
        selectionBar.addView(button("Drive",true){ startOffload(selected.values.toList()) }.apply{contentDescription="Move or offload selected files to Google Drive"},LinearLayout.LayoutParams(-2,dp(44)).apply{marginStart=dp(4)})
        selectionBar.addView(button("Delete",false){ confirmMutation(selected.values.toList(),null) }.apply{setTextColor(danger);background=round(surface,9,line)},LinearLayout.LayoutParams(-2,dp(44)).apply{marginStart=dp(4)})
        selectionBar.addView(button("More ▾",false){ selectionActions() },LinearLayout.LayoutParams(-2,dp(44)).apply{marginStart=dp(4)})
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
            page=="Index"->refreshIndexOverview()
            savedInstanceState?.getString("page")=="Cleanup"&&granted()->analyzeCleanup()
            page=="Search"&&searchTerm.isNotBlank()&&granted()->find()
        }
        loadLocalReceipts(reconcile=!DriveTransferService.isRunning())
        when(intent?.getStringExtra("open_page")){
            "Drive"->{page="Drive";openedGroup=null;render(false)}
            "Index"->{page="Index";openedGroup=null;render(false);refreshIndexOverview()}
        }
        DriveTransferService.addListener(driveTransferListener)
        limit=keepLimit;pendingListFirst=keepFirst;pendingListOffset=keepOffset;pendingScrollY=keepY
        // The box shows the unsubmitted draft again; results are the active search.
        if(page=="Search"&&draftQuery!=query.text.toString())query.setText(draftQuery)
    }
    override fun onNewIntent(intent:Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        when(intent.getStringExtra("open_page")){
            "Drive"->openDrivePage()
            "Index"->switch("Index")
        }
    }
    // Place, folder, search and selection survive process death. Views whose data
    // cannot be rebuilt without a paid request or a hash scan (AI groups,
    // duplicates) reopen on Storage instead; Drive transfers reopen from the
    // local SQLite journal without requiring authorization. Restored selection
    // metadata is revalidated before any mutation, as before.
    private fun restoreState(state:Bundle?) {
        if(state==null)return
        val restoredPage=state.getString("page") ?: "Home"
        page=if(restoredPage in setOf("Files","Search","Largest","Drive","Index"))restoredPage else "Home"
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
        if(name=="Index")refreshIndexOverview()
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
        val pickerRunning=driveRunning && driveTransferState.isPickerCopy
        cancel.visibility=if(driveRunning||busy||searching||contentSearching||analyzing)View.VISIBLE else View.GONE
        cancel.text=when{pickerRunning->"Stop copy";driveRunning->"Pause Drive";busy->"Stop task";searching||contentSearching->"Stop search";else->"Stop scan"}
        analysisStatus.text=analysisMessage
        analysisStatus.visibility=if(analyzing||page=="Home"&&analysisMessage.isNotBlank())View.VISIBLE else View.GONE
        if(::engineStatus.isInitialized){
            val text=when{
                pickerRunning->driveTransferState.accountEmail.ifBlank{"Document Picker"}+" · background copy"
                driveRunning->"Google Drive · background transfer"
                else->taskEngine ?: if(openedGroup?.ai==true)"Claude · AI suggestions" else when(page){"Search"->searchEngine;"Groups"->if(openedGroup?.ai ?: aiGroups.isNotEmpty())"Claude · AI suggestions" else "Local · review";else->"Local · files & storage"}
            }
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
    private fun refreshLiveDriveBanner() {
        if(!::liveDriveBanner.isInitialized)return
        val st=driveTransferState
        if(!st.running || page=="Drive"){
            liveDriveBanner.visibility=View.GONE
            return
        }
        liveDriveBanner.visibility=View.VISIBLE
        liveBannerTitle.text=if(st.isPickerCopy){
            "Copying via "+st.accountEmail.ifBlank{"Document Picker"}+" · "+st.batchPercent+"%"
        }else{
            "Uploading to Google Drive · "+st.batchPercent+"%"
        }
        liveBannerRate.text=st.rateAndEtaLabel(this)
        liveBannerSub.text=if(st.itemTotal>0L && (st.stage.startsWith("Transferring") || st.stage.startsWith("Copying"))){
            "File "+st.currentIndex+"/"+st.totalItems+" · "+st.currentFileName+" ("+bytes(st.itemSent)+" / "+bytes(st.itemTotal)+")"
        }else{
            "File "+st.currentIndex.coerceAtLeast(1)+"/"+st.totalItems.coerceAtLeast(1)+" · "+st.stage
        }
        val hashingBeforeBytes=st.batchSent==0L && (st.stage.contains("Preparing") || st.stage.contains("Starting") || st.stage.contains("SHA-256"))
        liveBannerBar.isIndeterminate=st.batchTotal==0L || hashingBeforeBytes
        if(!liveBannerBar.isIndeterminate)liveBannerBar.progress=st.batchPercent
    }
    private fun render(resetScroll:Boolean=true) {
        CrashReport.operation=page+if(page=="Search")" / "+searchSort.name else ""
        title.text=openedGroup?.name ?: when(page){"Files"->"Files";"Search"->"Search";"Groups"->"Review groups";"Largest"->"Largest files";"Copies"->"Duplicate files";"Cleanup"->"Cleanup recommendations";"Drive"->"Drive transfers";"Index"->"Content & OCR index";else->"Storage"}
        // One chrome everywhere: the search bar stays put on every page.
        // Inside an opened group it hides, because searching would abandon
        // the group; the hint still names what the box means here.
        searchBar.visibility=if(openedGroup==null)View.VISIBLE else View.GONE
        query.hint=if(page=="Files"&&folder.isNotEmpty())"Search "+folder.substringAfterLast('/') else if(page=="Groups")"Describe files to organize" else "Search files · *.zip"
        tabs.forEach{(name,b)->val active=if(name=="Files")page in setOf("Files","Search") else page !in setOf("Files","Search"); b.background=round(if(active)raised else surface,12,if(active)line else null);b.setTextColor(if(active)accent else muted);b.compoundDrawableTintList=ColorStateList.valueOf(if(active)accent else muted);b.setTypeface(b.typeface,if(active)Typeface.BOLD else Typeface.NORMAL)}
        selectionBar.visibility=if(selected.isEmpty())View.GONE else View.VISIBLE
        selectionLabel.text=selected.size.toString()+" selected · "+bytes(selected.values.sumOf{it.bytes})
        refreshLiveDriveBanner()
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
            "Index"->indexPage()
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
        val directHomeReceipts=receipts.filter(::isDirectDriveReceipt)
        val pendingReceipts=directHomeReceipts.count{it.isPending}
        val readyReceipts=directHomeReceipts.count{it.isReadyForRemoval}
        val driveBadge=if(driveTransferState.running){
            (if(driveTransferState.isPickerCopy)"Copying " else "Uploading ")+driveTransferState.batchPercent+"%"
        }else listOfNotNull(
            if(pendingReceipts>0)"$pendingReceipts pending" else null,
            if(readyReceipts>0)"$readyReceipts verified" else null
        ).joinToString(" · ")
        recoveryRow(recovery,R.drawable.ic_cloud_outline,"Drive transfers","Verified Google Drive offloads & copy-only exports",
            driveBadge){openDrivePage()}
        val idxCount=indexOverview?.indexedFiles ?: indexStats?.files ?: 0
        recoveryRow(recovery,R.drawable.ic_ai_outline,"Content & OCR index","Search inside PDFs, Office docs, code, and images",
            if(idxCount>0)"$idxCount indexed" else "",last=true){switch("Index")}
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
            AlertDialog.Builder(this).setTitle("Folder actions").setItems(arrayOf("New folder…","Organize folder with AI","Index folder contents","Refresh folder")){_,i->
                when(i){
                    0->promptCreateFolder(folder){created->folder=created;invalidateBrowse();render()}
                    1->group(folderScope=true)
                    2->indexBatch(folder)
                    else->{invalidateBrowse();render(false)}
                }
            }.show()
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
        val filtered=largestItems.filter{largestCategory.matches(it)}
        row("Select ▾" to {selectListed()},"Offload listed" to {
            val picks=if(selected.isNotEmpty())selected.values.toList() else filtered
            if(picks.isEmpty())status.text="No files in current filter" else startOffload(picks)
        },"AI group" to {group()})
        val chipScroll=HorizontalScrollView(this).apply{isHorizontalScrollBarEnabled=false}
        val chipRow=horizontal().apply{setPadding(0,dp(2),0,dp(4))}
        StorageToolkit.MediaCategory.entries.forEachIndexed{idx,cat->
            val active=cat==largestCategory
            val chip=button(cat.label,active){largestCategory=cat;render(false)}.apply{
                minHeight=dp(38);minimumHeight=dp(38);textSize=12f;setPadding(dp(12),0,dp(12),0)
                if(!active){background=round(raised,18,line);setTextColor(ink)}
                else{background=round(accent,18,null);setTextColor(darkInk)}
            }
            chipRow.addView(chip,LinearLayout.LayoutParams(-2,dp(38)).apply{if(idx>0)marginStart=dp(6)})
        }
        chipScroll.addView(chipRow)
        content.addView(chipScroll,LinearLayout.LayoutParams(-1,-2))
        val s=catalogSummary
        val subtitle=if(s==null)"Loading saved entries…"
            else filtered.size.toString()+" "+largestCategory.label.lowercase(Locale.ROOT)+" ("+bytes(filtered.sumOf{it.bytes})+") · "+s.count+" total cataloged"
        section("Largest cataloged files",subtitle)
        listEntries=filtered.map{ListEntry.Entry(Match(it))}
        if((s?.count ?: 0L)>largestItems.size)row("Load more" to {limit=largestItems.size+160;refreshCatalogView()})
        if(largestItems.isEmpty())message("Discovering files","Largest files appear as discoveries are committed. No full scan is required.")
        else if(filtered.isEmpty())message("No "+largestCategory.label.lowercase(Locale.ROOT)+" in loaded batch","Load more cataloged files or switch back to All.")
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
                    val allowCreate=dialogTitle=="Move to"
                    val headerActions=mutableListOf("Use this folder")
                    if(allowCreate)headerActions.add("+ New folder here…")
                    if(path.isNotEmpty())headerActions.add("Up one level")
                    val options=headerActions+dirs.map{it.substringAfterLast('/')}
                    AlertDialog.Builder(this).setTitle(dialogTitle+"\n"+(if(path.isEmpty())"Internal storage" else "/"+path))
                        .setItems(options.toTypedArray()){_,i->
                            when {
                                i==0 -> onPicked(path)
                                allowCreate && i==1 -> promptCreateFolder(path){created->pickScope(created,dialogTitle,onPicked)}
                                path.isNotEmpty() && i==(if(allowCreate)2 else 1) -> pickScope(path.substringBeforeLast('/',""),dialogTitle,onPicked)
                                else -> pickScope(dirs[i-headerActions.size],dialogTitle,onPicked)
                            }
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
    private fun refreshIndexOverview() {
        if(!granted())return
        browseWorker.submit {
            try {
                val ov=StorageToolkit.readSharedIndexOverview(index,storageRoot())
                ui {
                    indexOverview=ov
                    if(page=="Index"||page=="Home")render(false)
                }
            }catch(_:Exception){}
        }
    }
    private fun indexBatch(scopeFolder:String?=null) {
        if(!allowed())return
        val labelSuffix=if(scopeFolder.isNullOrEmpty())"" else " (/"+scopeFolder+")"
        runTask("Local · content indexing"+labelSuffix) {
            val full=files.snapshot()
            require(full.items.isNotEmpty()){"No cataloged files yet; let discovery run first"}
            val targetSnapshot=if(scopeFolder.isNullOrEmpty()) full else {
                val scope=Recovery.SearchScope(scopeFolder,true)
                val subset=full.items.filter{scope.includes(it.path)}
                require(subset.isNotEmpty()){"No cataloged files inside /$scopeFolder yet"}
                full.copy(items=subset)
            }
            val report=index.scanShared(targetSnapshot,{ui{taskEngine="Local AI · embedding content";taskUsesAi=true;refreshWork()}}){update(it)}
            val stats=index.sharedStats(full)
            val ov=StorageToolkit.readSharedIndexOverview(index,storageRoot())
            ui{indexStats=stats;indexOverview=ov;status.text=report.lineSequence().firstOrNull().orEmpty();safIndexReport=report;render(false)}
        }
    }
    private fun indexPage() {
        val ov=indexOverview
        val hero=card().apply{
            background=GradientDrawable(GradientDrawable.Orientation.TL_BR,intArrayOf(raised,surface)).apply{
                cornerRadius=dp(14).toFloat();setStroke(dp(1),line)
            }
            setPadding(dp(16),dp(14),dp(16),dp(14))
        }
        val head=horizontal().apply{gravity=Gravity.CENTER_VERTICAL}
        head.addView(iconBadge(R.drawable.ic_ai_outline,accent,34),LinearLayout.LayoutParams(dp(34),dp(34)).apply{marginEnd=dp(10)})
        val headText=vertical()
        headText.addView(label("On-Device Content & OCR Search",16,ink,true))
        headText.addView(label(ov?.modelStatus ?: "Checking local semantic encoder…",12,if(ov?.neuralReady==true)accent else muted))
        head.addView(headText,LinearLayout.LayoutParams(0,-2,1f))
        hero.addView(head)
        if(ov!=null){
            hero.addView(label("${ov.indexedFiles} searchable files · ${ov.chunks} text/OCR chunks · ${ov.embeddedChunks} semantic vectors",13,ink,true).apply{setPadding(0,dp(10),0,dp(3))})
            hero.addView(label(ov.stateSummary,11,muted))
        }else{
            hero.addView(label("Loading index coverage…",12,muted).apply{setPadding(0,dp(8),0,0)})
            refreshIndexOverview()
        }
        hero.addView(label("Plain-text queries in the top search bar automatically search filenames, PDF pages, Word documents (.docx), source code, and OCR text recognized inside images.",12,muted).apply{setPadding(0,dp(8),0,0)})

        row("Index next 250 files" to {indexBatch()},"Index chosen folder…" to {
            pickScope(folder,"Index folder"){chosen->indexBatch(chosen)}
        },primary=true)

        if(safIndexReport.isNotBlank()){
            val rep=card()
            rep.addView(label("Latest indexing report",13,accent,true))
            rep.addView(label(safIndexReport,12,ink).apply{setPadding(0,dp(4),0,0);setTextIsSelectable(true)})
        }

        val diagCard=card()
        diagCard.addView(label("Coverage & partial files",14,ink,true))
        val issueCount=ov?.issues?.size ?: 0
        diagCard.addView(label(if(issueCount==0)"All supported indexed files extracted cleanly." else "$issueCount indexed entries reported partial extraction or errors.",12,muted).apply{setPadding(0,dp(3),0,dp(8))})
        val diagBtns=horizontal()
        diagBtns.addView(button(if(showIndexIssues)"Hide issues" else "Inspect issues ($issueCount)",false){showIndexIssues=!showIndexIssues;render(false)},LinearLayout.LayoutParams(0,dp(42),1f))
        diagBtns.addView(button("Refresh stats",false){refreshIndexOverview()},LinearLayout.LayoutParams(0,dp(42),1f).apply{marginStart=dp(6)})
        diagCard.addView(diagBtns)
        if(showIndexIssues && ov!=null){
            val issueText=if(ov.issues.isEmpty())"No incomplete or failed files in shared catalog."
                else ov.issues.joinToString("\n"){it.path+" · "+it.state+(if(it.detail.isNotBlank())" ("+it.detail+")" else "")}
            diagCard.addView(label(issueText,11,muted).apply{setPadding(0,dp(8),0,0);setTextIsSelectable(true)})
        }

        val safCard=card()
        safCard.addView(label("Scoped External / SAF Folder Benchmark",14,ink,true))
        val tree=safTreeUri
        safCard.addView(label(
            if(tree==null)"Optional: attach a specific external or cloud document folder via Android's folder picker for full-folder rescans or Keyword vs. Neural Semantic retrieval comparisons."
            else "Attached folder: "+DocumentOffload.providerLabel(tree)+" · "+tree.lastPathSegment.orEmpty(),
            12,muted
        ).apply{setPadding(0,dp(3),0,dp(8))})
        val safRow1=horizontal()
        safRow1.addView(button(if(tree==null)"Choose SAF folder…" else "Change SAF folder…",false){
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION),975)
        },LinearLayout.LayoutParams(0,dp(42),1f))
        if(tree!=null){
            safRow1.addView(button("Index SAF folder",true){
                runTask("Local · indexing SAF folder"){
                    val rep=index.scan(tree,false){update(it)}
                    ui{safIndexReport=rep;status.text="SAF index complete";render(false)}
                }
            },LinearLayout.LayoutParams(0,dp(42),1f).apply{marginStart=dp(6)})
        }
        safCard.addView(safRow1)
        if(tree!=null){
            val safRow2=horizontal().apply{setPadding(0,dp(6),0,0)}
            safRow2.addView(button("Full rescan",false){
                runTask("Local · rescanning SAF folder"){
                    val rep=index.scan(tree,true){update(it)}
                    ui{safIndexReport=rep;status.text="Full SAF rescan complete";render(false)}
                }
            },LinearLayout.LayoutParams(0,dp(42),1f))
            safRow2.addView(button("Compare modes",false){promptCompareModes(tree)},LinearLayout.LayoutParams(0,dp(42),1f).apply{marginStart=dp(6)})
            safCard.addView(safRow2)
        }
    }
    private fun promptCompareModes(tree:Uri) {
        val box=vertical().apply{setPadding(dp(16),dp(10),dp(16),dp(6));setBackgroundColor(surface)}
        val qIn=styledInput("Search query (e.g. tax invoice)",query.text.toString().trim())
        val pIn=styledInput("Expected relative file path in folder","")
        box.addView(label("Compare Keyword, Neural Semantic, and Hybrid ranking latency on the attached SAF folder.",12,muted).apply{setPadding(0,0,0,dp(8))})
        box.addView(qIn,LinearLayout.LayoutParams(-1,-2).apply{bottomMargin=dp(8)})
        box.addView(pIn)
        AlertDialog.Builder(this).setTitle("Compare retrieval modes").setView(box)
            .setNegativeButton("Cancel",null)
            .setPositiveButton("Run benchmark"){_,_->
                val qText=qIn.text.toString().trim();val pText=pIn.text.toString().trim()
                if(qText.isEmpty()||pText.isEmpty()){status.text="Enter both a query and expected file path";return@setPositiveButton}
                runTask("Local AI · comparing retrieval modes"){
                    val trials=index.compare(tree,qText,pText)
                    val summary=trials.joinToString("\n"){t->"${t.mode}: ${t.millis} ms · " + (t.rank?.let{"rank #$it"} ?: "not in top 20")}
                    ui{safIndexReport="Benchmark for '$qText' → $pText\n$summary";render(false)}
                }
            }.show()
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
    private fun styledInput(hintText:String,initialText:String="",password:Boolean=false)=EditText(this).apply{
        hint=hintText
        if(initialText.isNotEmpty())setText(initialText)
        setHintTextColor(muted);setTextColor(ink);textSize=14f
        setSingleLine(true)
        if(password){
            inputType=InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            isSaveEnabled=false
        }
        background=round(raised,10,line)
        setPadding(dp(12),dp(10),dp(12),dp(10))
    }
    private fun copyToClipboard(clipLabel:String,value:String,toastMsg:String){
        (getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager)
            .setPrimaryClip(ClipData.newPlainText(clipLabel,value))
        Toast.makeText(this,toastMsg,Toast.LENGTH_SHORT).show()
    }
    private fun preferences() {
        val outer=vertical().apply{setPadding(dp(14),dp(10),dp(14),dp(10));setBackgroundColor(bg)}
        fun settingsCard():LinearLayout=vertical().apply{
            background=round(surface,12,line);setPadding(dp(14),dp(12),dp(14),dp(12))
            outer.addView(this,LinearLayout.LayoutParams(-1,-2).apply{bottomMargin=dp(10)})
        }

        val driveCard=settingsCard()
        driveCard.addView(label("Google Drive & Transfers",15,ink,true))
        val mirrorBox=CheckBox(this).apply{
            text="Mirror subfolders under '${DriveOffload.OFFLOAD_ROOT_FOLDER}' (Direct API) or chosen SAF folder"
            isChecked=driveMirrorPref()
            setTextColor(ink);textSize=12.5f;buttonTintList=ColorStateList.valueOf(accent)
            setOnCheckedChangeListener{_,checked->setDriveMirrorPref(checked)}
        }
        val moveModeBox=CheckBox(this).apply{
            text="Move mode (Direct Google Drive API only): offer local deletion after server SHA-256 verification"
            isChecked=driveMoveModePref()
            setTextColor(ink);textSize=12.5f;buttonTintList=ColorStateList.valueOf(accent)
            setOnCheckedChangeListener{_,checked->setDriveMoveModePref(checked)}
        }
        driveCard.addView(mirrorBox,LinearLayout.LayoutParams(-1,-2).apply{topMargin=dp(6)})
        driveCard.addView(moveModeBox,LinearLayout.LayoutParams(-1,-2).apply{topMargin=dp(4);bottomMargin=dp(6)})
        val sha1=DocumentOffload.apkSigningSha1(this)
        if(sha1!=null){
            driveCard.addView(label("APK OAuth SHA-1: $sha1",11,muted).apply{setPadding(0,0,0,dp(6));setTextIsSelectable(true)})
            driveCard.addView(button("Copy OAuth SHA-1 & package",false){
                copyToClipboard("OAuth Android Client","$packageName\nSHA-1: $sha1","Copied package & SHA-1")
            })
        }

        val idxCard=settingsCard()
        idxCard.addView(label("Content & OCR Search Index",15,ink,true))
        idxCard.addView(label("Extract and embed local PDFs, Word docs, code, and image text for instant on-device search.",12,muted).apply{setPadding(0,dp(3),0,dp(8))})
        val idxBtns=horizontal()
        val dialogRef=arrayOfNulls<AlertDialog>(1)
        idxBtns.addView(button("Open Index & OCR",true){dialogRef[0]?.dismiss();switch("Index")},LinearLayout.LayoutParams(0,dp(42),1f))
        idxBtns.addView(button("Index next 250",false){dialogRef[0]?.dismiss();indexBatch()},LinearLayout.LayoutParams(0,dp(42),1f).apply{marginStart=dp(6)})
        idxCard.addView(idxBtns)

        val aiCard=settingsCard()
        aiCard.addView(label("Claude Haiku Organization",15,ink,true))
        aiCard.addView(label(if(keys.configured())"API key saved in Android Keystore-protected storage." else "Optional: enter an Anthropic API key to enable Claude-assisted file grouping.",12,muted).apply{setPadding(0,dp(3),0,dp(8))})
        val input=styledInput(if(keys.configured())"Replace Anthropic API key (optional)" else "Anthropic API key",password=true)
        aiCard.addView(input,LinearLayout.LayoutParams(-1,-2).apply{bottomMargin=dp(6)})
        aiCard.addView(label("Requests require explicit approval before excerpts leave the device.",11,muted).apply{setPadding(0,0,0,dp(8))})
        val aiBtns=horizontal()
        aiBtns.addView(button("Anthropic Console",false){startActivity(Intent(Intent.ACTION_VIEW,Uri.parse("https://platform.claude.com/settings/keys")))},LinearLayout.LayoutParams(0,dp(42),1f))
        if(keys.configured()){
            aiBtns.addView(button("Remove key",false){
                try{keys.clear();dialogRef[0]?.dismiss();status.text="Removed saved API key";render(false)}
                catch(_:Exception){status.text="Unable to clear key"}
            }.apply{setTextColor(danger)},LinearLayout.LayoutParams(0,dp(42),1f).apply{marginStart=dp(6)})
        }
        aiCard.addView(aiBtns)

        val appCard=settingsCard()
        val pkg=packageManager.getPackageInfo(packageName,0)
        appCard.addView(label("Build ${pkg.versionName} (${pkg.longVersionCode}) · $packageName",12,muted))
        CrashReport.last(this)?.let{report->
            appCard.addView(button("Copy last crash report",false){
                copyToClipboard("File Manager crash",report,"Crash report copied")
            }.apply{setPadding(dp(10),0,dp(10),0)},LinearLayout.LayoutParams(-1,dp(42)).apply{topMargin=dp(8)})
        }

        val sc=ScrollView(this).apply{addView(outer)}
        val dialog=AlertDialog.Builder(this).setTitle("Settings").setView(sc).setNegativeButton("Close",null).setPositiveButton("Save key",null).create()
        dialogRef[0]=dialog
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener{
            if(input.text.isBlank()){dialog.dismiss();return@setOnClickListener}
            if(busy){input.error="Finish the active task before changing credentials";return@setOnClickListener}
            try {
                val key=input.text.toString().trim()
                keys.save(key);check(keys.read()==key){"Saved key could not be read"}
                input.text.clear();dialog.dismiss();status.text="API key saved in Android Keystore";render(false)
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
                "Google OAuth client needs Android package & SHA-1 registration in Cloud Console (DEVELOPER_ERROR)."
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
    private fun showDriveApiSetupDialog(
        headline:String,
        detailMessage:String,
        activationUrl:String?=null,
        projectId:String?=null,
        fallbackItems:List<Recovery.Item> = emptyList()
    ){
        val body=vertical().apply{setPadding(dp(16),dp(12),dp(16),dp(12));setBackgroundColor(bg)}
        val cardBox=vertical().apply{
            background=round(surface,12,line);setPadding(dp(14),dp(12),dp(14),dp(12))
        }
        cardBox.addView(label(headline,15,accent,true))
        cardBox.addView(label(detailMessage,12.5f.toInt(),ink).apply{setPadding(0,dp(6),0,dp(8))})
        if(!projectId.isNullOrBlank()){
            cardBox.addView(label("Google Cloud project: $projectId",12,muted).apply{setPadding(0,0,0,dp(4));setTextIsSelectable(true)})
        }
        val sha1=DocumentOffload.apkSigningSha1(this)
        cardBox.addView(label("Package: $packageName"+(if(sha1!=null)"\nSigning SHA-1: $sha1" else ""),11,muted).apply{setPadding(0,0,0,dp(10));setTextIsSelectable(true)})

        val dialogHolder=arrayOfNulls<AlertDialog>(1)
        val consoleUrl=activationUrl ?: "https://console.cloud.google.com/apis/library/drive.googleapis.com"
        cardBox.addView(button(if(activationUrl!=null)"Enable Drive API in Google Cloud Console" else "Open Google Cloud Drive API Library",true){
            try{startActivity(Intent(Intent.ACTION_VIEW,Uri.parse(consoleUrl)))}
            catch(_:Exception){copyToClipboard("Drive API URL",consoleUrl,"Console URL copied")}
        },LinearLayout.LayoutParams(-1,dp(46)).apply{bottomMargin=dp(6)})
        if(sha1!=null){
            cardBox.addView(button("Copy Package & Signing SHA-1",false){
                copyToClipboard("OAuth SHA-1","$packageName\nSHA-1: $sha1","Copied package & SHA-1")
            },LinearLayout.LayoutParams(-1,dp(44)).apply{bottomMargin=if(fallbackItems.isNotEmpty())dp(10) else 0})
        }
        if(fallbackItems.isNotEmpty()){
            cardBox.addView(label("Need a copy-only export while Cloud Console setup finishes? Android's Document Picker can copy ${fallbackItems.size} file(s) (${bytes(fallbackItems.sumOf{it.bytes})}), but provider staging is not cloud-commit proof so local originals remain kept.",11,muted).apply{setPadding(0,0,0,dp(6))})
            cardBox.addView(button("Copy via Document Picker (Copy-Only, ${fallbackItems.size})",false){
                dialogHolder[0]?.dismiss()
                beginDocumentCreateFlow(fallbackItems,emptyList())
            },LinearLayout.LayoutParams(-1,dp(44)))
        }
        body.addView(cardBox)
        val dlg=AlertDialog.Builder(this).setTitle("Direct Google Drive API Setup")
            .setView(ScrollView(this).apply{addView(body)})
            .setNegativeButton("Close",null).create()
        dialogHolder[0]=dlg
        dlg.show()
    }
    private fun handleDriveError(
        e:Exception,
        fallbackItems:List<Recovery.Item> = emptyList(),
        @Suppress("UNUSED_PARAMETER") promptDelete:Boolean=driveMoveModePref()
    ){
        val msg=e.message ?: e.javaClass.simpleName
        status.text="Drive error: $msg"
        val de=e as? DriveOffload.DriveException
        val api=e as? com.google.android.gms.common.api.ApiException
        if(de!=null && (de.isApiNotEnabled || de.kind==DriveOffload.ErrorKind.PERMISSION_DENIED)){
            val title=if(de.isApiNotEnabled)"Google Drive API is disabled in Cloud Console" else "Direct Google Drive API access denied"
            val explanation=if(de.isApiNotEnabled){
                "Your OAuth sign-in succeeded, but Google Drive API (drive.googleapis.com) is not enabled on your Cloud project yet (HTTP ${de.httpCode} · ${de.reason.ifBlank{"accessNotConfigured"}}).\n\nEnable the Drive API below for server-verified cloud offloads and verified local removal, or use Android's Document Picker for an immediate copy-only export (originals kept)."
            }else{
                "$msg\n\nFix Direct Drive API access for server-verified offload, or use Android's Document Picker for a copy-only export (originals kept)."
            }
            showDriveApiSetupDialog(title,explanation,de.activationUrl,de.projectId,fallbackItems)
        }else if(api?.statusCode==com.google.android.gms.common.api.CommonStatusCodes.DEVELOPER_ERROR){
            showDriveApiSetupDialog(
                "OAuth Client SHA-1 Registration Needed",
                "Direct Google Drive OAuth returned DEVELOPER_ERROR because this APK's package name and signing SHA-1 are not registered on an Android OAuth Client in Google Cloud Console.\n\nRegister the package & SHA-1 below for server-verified Drive offloads, or use Android's Document Picker for a copy-only export (originals kept).",
                null,null,fallbackItems
            )
        }else{
            AlertDialog.Builder(this).setTitle("Google Drive notice").setMessage(msg).setPositiveButton("OK",null).show()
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
    private fun driveAuthorize(
        fallbackItems:List<Recovery.Item> = emptyList(),
        promptDelete:Boolean=driveMoveModePref(),
        next:(String)->Unit
    ){
        if(!allowed())return
        if(busy){status.text="Finish or stop the active task first";Toast.makeText(this,"Task active",Toast.LENGTH_SHORT).show();return}
        if(driveContinuation!=null){status.text="Google authorization already in progress";return}
        driveContinuation=next
        authFallbackItems=fallbackItems
        authPromptDelete=promptDelete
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
                }.addOnFailureListener(this){e->
                    val fb=authFallbackItems;val pd=authPromptDelete
                    driveContinuation=null;authFallbackItems=emptyList()
                    status.text=describeAuthFailure(e)
                    if(e is com.google.android.gms.common.api.ApiException && e.statusCode==com.google.android.gms.common.api.CommonStatusCodes.DEVELOPER_ERROR){
                        handleDriveError(e,fb,pd)
                    }
                }
        }catch(e:Exception){driveContinuation=null;authFallbackItems=emptyList();status.text="Google authorization unavailable: "+(e.message ?: e.javaClass.simpleName)}
    }
    private fun acceptDrive(token:String?,grantedScopes:List<String> = emptyList()){
        val next=driveContinuation;driveContinuation=null;authFallbackItems=emptyList()
        if(token.isNullOrBlank()||next==null){status.text="Drive authorization cancelled or unavailable";return}
        if(grantedScopes.isNotEmpty() && DriveOffload.SCOPE !in grantedScopes){
            status.text="Drive permission (drive.file) was not granted";return
        }
        next(token)
    }
    private fun beginDocumentCreateFlow(items:List<Recovery.Item>,extraNotes:List<String>){
        if(DriveTransferService.isRunning()){status.text="A transfer is already running";openDrivePage();return}
        if(items.isEmpty())return
        pendingPickerItems=items
        pendingPickerUris.clear()
        pendingPickerIndex=0
        pendingPickerExtraNotes=extraNotes
        launchNextDocumentCreate()
    }
    private fun launchNextDocumentCreate(){
        if(pendingPickerIndex>=pendingPickerItems.size){
            val items=pendingPickerItems
            val uris=LinkedHashMap(pendingPickerUris)
            val notes=pendingPickerExtraNotes
            pendingPickerItems=emptyList();pendingPickerUris.clear();pendingPickerIndex=0
            startDocumentTransferBatch(items,DocumentOffload.TargetSpec(perFileUris=uris),notes)
            return
        }
        val current=pendingPickerItems[pendingPickerIndex]
        val total=pendingPickerItems.size
        if(total>1){
            val msg="Choose copy destination (${pendingPickerIndex+1}/$total): ${current.file.name}"
            status.text=msg
            Toast.makeText(this,msg,Toast.LENGTH_SHORT).show()
        }else{
            status.text="Choose copy destination for ${current.file.name}…"
        }
        val intent=Intent(Intent.ACTION_CREATE_DOCUMENT).apply{
            addCategory(Intent.CATEGORY_OPENABLE)
            type=DocumentOffload.mimeTypeFor(current.file)
            putExtra(Intent.EXTRA_TITLE,current.file.name)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        try{
            startActivityForResult(intent,973)
        }catch(e:Exception){
            pendingPickerItems=emptyList();pendingPickerUris.clear()
            status.text="Document picker unavailable: "+(e.message ?: e.javaClass.simpleName)
        }
    }
    private fun beginDocumentTreeFlow(items:List<Recovery.Item>,extraNotes:List<String>){
        if(DriveTransferService.isRunning()){status.text="A transfer is already running";openDrivePage();return}
        pendingTreeItems=items
        pendingTreeExtraNotes=extraNotes
        val intent=Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply{
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        try{
            startActivityForResult(intent,974)
        }catch(e:Exception){
            pendingTreeItems=emptyList()
            status.text="Folder picker unavailable: "+(e.message ?: e.javaClass.simpleName)
        }
    }
    private fun startDocumentTransferBatch(
        items:List<Recovery.Item>,
        targets:DocumentOffload.TargetSpec,
        extraNotes:List<String>
    ){
        if(DriveTransferService.isRunning()){status.text="A transfer is already running";openDrivePage();return}
        val sampleUri=targets.treeUri ?: targets.perFileUris.values.firstOrNull()
        val info=DocumentOffload.classifyProvider(sampleUri)
        val account=DriveOffload.Account(DocumentOffload.COPY_ONLY_ACCOUNT_ID,info.label)
        requestNotificationPermissionIfNeeded()
        val started=DriveTransferService.startBatch(
            this,
            DriveTransferService.JobRequest(
                token="",
                account=account,
                root=storageRoot().canonicalFile,
                items=items,
                mirrorFolders=targets.mirrorFolders,
                extraNotes=extraNotes,
                documentTargets=targets,
                promptDeleteAfterVerify=false
            )
        )
        if(!started){
            status.text=DriveTransferService.lastStartError ?: "Could not start background copy"
        }
        openDrivePage()
    }
    private fun cancelRemainingDocumentPicks(){
        val pickedItems=pendingPickerItems.filter{pendingPickerUris.containsKey(it.path)}
        val pickedUris=LinkedHashMap(pendingPickerUris)
        val notes=pendingPickerExtraNotes
        pendingPickerItems=emptyList();pendingPickerUris.clear();pendingPickerIndex=0
        if(pickedItems.isNotEmpty()){
            AlertDialog.Builder(this)
                .setTitle("Copy ${pickedItems.size} chosen file(s)?")
                .setMessage("You picked destinations for ${pickedItems.size} file(s) before stopping selection. Local originals will be kept.")
                .setNegativeButton("Cancel all"){_,_->status.text="Copy cancelled"}
                .setPositiveButton("Start copy (${pickedItems.size})"){_,_->
                    startDocumentTransferBatch(pickedItems,DocumentOffload.TargetSpec(perFileUris=pickedUris),notes)
                }.show()
        }else{
            status.text="Destination selection cancelled"
        }
    }
    override fun onActivityResult(requestCode:Int,resultCode:Int,data:Intent?){
        super.onActivityResult(requestCode,resultCode,data)
        when(requestCode){
            971 -> {
                val fb=authFallbackItems;val pd=authPromptDelete
                if(resultCode!=RESULT_OK){driveContinuation=null;authFallbackItems=emptyList();status.text="Drive authorization cancelled";return}
                try{
                    val auth=com.google.android.gms.auth.api.identity.Identity.getAuthorizationClient(this).getAuthorizationResultFromIntent(data)
                    acceptDrive(auth.accessToken,auth.grantedScopes)
                }catch(e:Exception){
                    driveContinuation=null;authFallbackItems=emptyList()
                    status.text=describeAuthFailure(e)
                    if(e is com.google.android.gms.common.api.ApiException && e.statusCode==com.google.android.gms.common.api.CommonStatusCodes.DEVELOPER_ERROR){
                        handleDriveError(e,fb,pd)
                    }
                }
            }
            973 -> {
                val uri=data?.data
                if(resultCode==RESULT_OK && uri!=null && pendingPickerIndex<pendingPickerItems.size){
                    val item=pendingPickerItems[pendingPickerIndex]
                    if(pendingPickerUris.values.any{it==uri}){
                        AlertDialog.Builder(this)
                            .setTitle("Duplicate destination selected")
                            .setMessage("That destination URI was already chosen for another file in this batch. Pick a distinct destination so existing copies are not overwritten.")
                            .setNegativeButton("Stop selection"){_,_->cancelRemainingDocumentPicks()}
                            .setPositiveButton("Choose again"){_,_->launchNextDocumentCreate()}
                            .show()
                        return
                    }
                    val docTransport=DocumentOffload.ContentResolverTransport(applicationContext)
                    if(docTransport.isSamePhysicalFile(item.file,uri)){
                        AlertDialog.Builder(this)
                            .setTitle("Cannot overwrite source file")
                            .setMessage("The chosen destination resolves to the local source file itself (${item.file.name}). Pick a different folder or file name.")
                            .setNegativeButton("Stop selection"){_,_->cancelRemainingDocumentPicks()}
                            .setPositiveButton("Choose again"){_,_->launchNextDocumentCreate()}
                            .show()
                        return
                    }
                    try{
                        docTransport.ensureTargetNotPopulated(uri)
                    }catch(e:Exception){
                        AlertDialog.Builder(this)
                            .setTitle("Destination already exists")
                            .setMessage((e.message ?: "Selected destination document already contains data.")+" Pick a new file name so existing files are not overwritten.")
                            .setNegativeButton("Stop selection"){_,_->cancelRemainingDocumentPicks()}
                            .setPositiveButton("Choose again"){_,_->launchNextDocumentCreate()}
                            .show()
                        return
                    }
                    try{
                        val flags=data.flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                        contentResolver.takePersistableUriPermission(uri,if(flags!=0)flags else (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION))
                    }catch(_:Exception){}
                    pendingPickerUris[item.path]=uri
                    pendingPickerIndex++
                    root.post{if(!isFinishing&&!isDestroyed)launchNextDocumentCreate()}
                }else{
                    cancelRemainingDocumentPicks()
                }
            }
            974 -> {
                val tree=data?.data
                val items=pendingTreeItems;val notes=pendingTreeExtraNotes
                pendingTreeItems=emptyList()
                if(resultCode==RESULT_OK && tree!=null && items.isNotEmpty()){
                    try{
                        contentResolver.takePersistableUriPermission(tree,Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                    }catch(_:Exception){}
                    startDocumentTransferBatch(items,DocumentOffload.TargetSpec(treeUri=tree,mirrorFolders=driveMirrorPref()),notes)
                }else{
                    status.text="Folder selection cancelled"
                }
            }
            975 -> {
                val tree=data?.data
                if(resultCode==RESULT_OK && tree!=null){
                    try{contentResolver.takePersistableUriPermission(tree,Intent.FLAG_GRANT_READ_URI_PERMISSION)}catch(_:Exception){}
                    safTreeUri=tree
                    status.text="Attached SAF folder for indexing"
                    if(page=="Index")render(false)
                }
            }
        }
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
    private fun startOffload(items:List<Recovery.Item>,directPickerOnly:Boolean=false){
        if(!mutationReady()||items.isEmpty())return
        runTask("Local · checking files for Google Drive transfer"){
            val (valid,rejected,rounded)=preflightForDrive(items)
            ui{
                if(!granted())return@ui
                if(valid.isEmpty()){
                    AlertDialog.Builder(this).setTitle("No eligible files")
                        .setMessage(rejected.take(25).joinToString("\n").ifBlank{"Selected files changed or are unavailable."})
                        .setPositiveButton("OK",null).show()
                    return@ui
                }
                if(directPickerOnly){
                    beginDocumentCreateFlow(valid,rejected)
                    return@ui
                }
                val outer=vertical().apply{setPadding(dp(14),dp(10),dp(14),dp(10));setBackgroundColor(bg)}
                val summaryCard=vertical().apply{
                    background=round(surface,12,line);setPadding(dp(14),dp(12),dp(14),dp(12))
                    outer.addView(this,LinearLayout.LayoutParams(-1,-2).apply{bottomMargin=dp(10)})
                }
                summaryCard.addView(label("${valid.size} file${if(valid.size==1)"" else "s"} · ${bytes(valid.sumOf{it.bytes})}",16,ink,true))
                if(valid.size<=3){
                    summaryCard.addView(label(valid.joinToString("\n"){it.path},11,accent).apply{setPadding(0,dp(4),0,dp(4))})
                }
                if(rounded>0)summaryCard.addView(label("$rounded provisional timestamp(s) refreshed from storage.",11,muted))
                if(rejected.isNotEmpty()){
                    summaryCard.addView(label("${rejected.size} changed/unavailable file(s) excluded.",12,danger,true).apply{setPadding(0,dp(4),0,0)})
                }
                val moveCheck=CheckBox(this).apply{
                    text="Move mode (Direct Google Drive API only): prompt to delete local originals after server SHA-256 verification"
                    isChecked=driveMoveModePref()
                    setTextColor(ink);textSize=12.5f
                    buttonTintList=ColorStateList.valueOf(accent)
                    setPadding(0,dp(8),0,dp(4))
                }
                summaryCard.addView(moveCheck)
                summaryCard.addView(label("Safety guarantee: local files are never deleted during upload. Local removal is enabled only when Direct Google Drive Cloud API confirms remote byte-size and server SHA-256. Document/Folder Picker routes are copy-only and always retain local originals.",11,muted))

                val dlgHolder=arrayOfNulls<AlertDialog>(1)
                fun methodCard(titleText:String,descText:String,btnText:String,primary:Boolean,onClick:(Boolean)->Unit){
                    val c=vertical().apply{
                        background=round(if(primary)raised else surface,12,if(primary)accent else line)
                        setPadding(dp(14),dp(12),dp(14),dp(12))
                        outer.addView(this,LinearLayout.LayoutParams(-1,-2).apply{bottomMargin=dp(8)})
                    }
                    c.addView(label(titleText,14,if(primary)accent else ink,true))
                    c.addView(label(descText,12,muted).apply{setPadding(0,dp(3),0,dp(10))})
                    c.addView(button(btnText,primary){
                        val moveMode=moveCheck.isChecked
                        setDriveMoveModePref(moveMode)
                        dlgHolder[0]?.dismiss()
                        onClick(moveMode)
                    },LinearLayout.LayoutParams(-1,dp(44)))
                }

                methodCard(
                    "Direct Google Drive Cloud API (Verified Offload)",
                    "Uploads directly into '${DriveOffload.OFFLOAD_ROOT_FOLDER}' with resumable sessions, independent Drive server SHA-256 verification, and optional verified local removal.",
                    "Connect Direct Drive API…",
                    true
                ){moveMode->
                    driveAuthorize(fallbackItems=valid,promptDelete=moveMode){token->
                        confirmDriveAccount(token,valid,moveMode,rejected)
                    }
                }

                methodCard(
                    "Copy via Android Document Picker (Copy-Only)",
                    "Streams a copy to a destination chosen in Android's system picker (Drive app, Downloads, or cloud storage). Provider read-back checks written stream bytes only — cloud upload completion is not verified and local originals stay kept.",
                    if(valid.size==1)"Copy via Document Picker…" else "Pick Copy Destinations (${valid.size} files)…",
                    false
                ){_->beginDocumentCreateFlow(valid,rejected)}

                methodCard(
                    "Copy Batch to Folder (SD / USB / SAF · Copy-Only)",
                    "Creates new copies inside a chosen directory tree without overwriting existing files. Copy-only; local originals stay kept.",
                    "Copy to Destination Folder…",
                    false
                ){_->beginDocumentTreeFlow(valid,rejected)}

                val dlg=AlertDialog.Builder(this).setTitle("Verified Google Drive Offload & Copy")
                    .setView(ScrollView(this).apply{addView(outer)})
                    .setNegativeButton("Cancel",null).create()
                dlgHolder[0]=dlg
                dlg.show()
            }
        }
    }
    private fun driveMirrorPref():Boolean=getSharedPreferences("drive_prefs",MODE_PRIVATE).getBoolean("mirror_folders",true)
    private fun setDriveMirrorPref(mirror:Boolean){getSharedPreferences("drive_prefs",MODE_PRIVATE).edit().putBoolean("mirror_folders",mirror).apply()}
    private fun driveMoveModePref():Boolean=getSharedPreferences("drive_prefs",MODE_PRIVATE).getBoolean("move_mode_prompt_delete",true)
    private fun setDriveMoveModePref(move:Boolean){getSharedPreferences("drive_prefs",MODE_PRIVATE).edit().putBoolean("move_mode_prompt_delete",move).apply()}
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
        refreshLiveDriveBanner()
        if(next.running){
            val rate=next.rateAndEtaLabel(this).let{if(it.isNotEmpty())" · $it" else ""}
            val prefix=if(next.isPickerCopy)"Copy " else "Drive "
            val detail=if(next.itemTotal>0L && (next.stage.startsWith("Transferring") || next.stage.startsWith("Copying"))){
                prefix+next.currentIndex+"/"+next.totalItems+" · "+next.currentFileName+" · "+bytes(next.itemSent)+"/"+bytes(next.itemTotal)+" ("+next.batchPercent+"%"+rate+")"
            }else{
                prefix+next.currentIndex.coerceAtLeast(1)+"/"+next.totalItems.coerceAtLeast(1)+" · "+next.stage
            }
            status.text=detail
            refreshWork()
            if(page=="Drive"||page=="Home")render(false)
        }else if(prevRunning || next.resultSequence>handledDriveResultSeq){
            val showDialog=next.resultSequence>handledDriveResultSeq && next.lastResult!=null
            handledDriveResultSeq=next.resultSequence
            status.text=next.stage
            refreshWork()
            browseWorker.submit{
                val saved=try{offloadJournal.allReceipts()}catch(_:Exception){receipts}
                ui{
                    receipts=saved
                    if(page=="Home"||page=="Drive")render(false)
                    if(showDialog)showTransferCompletionDialog(next,saved)
                }
            }
        }
    }
    private fun showTransferCompletionDialog(next:DriveTransferService.ProgressState,savedReceipts:List<OffloadJournal.Entry>){
        val result=next.lastResult ?: return
        val accountEmail=next.accountEmail
        if(next.isPickerCopy){
            val report=buildString{
                append(next.stage).append('\n')
                if(accountEmail.isNotBlank())append("Provider: ").append(accountEmail).append('\n')
                append("\nNote: Provider stream read-back matched written bytes for copied items, but Android SAF providers may stage uploads locally before syncing to the cloud. Cloud durability is not verified and local originals remain untouched.\n")
                if(result.blocker!=null)append("\nStopped early: ").append(result.blocker).append('\n')
                if(next.lastExtraNotes.isNotEmpty()){
                    append("\nSkipped before copy:\n")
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
            val details=TextView(this).apply{
                text=report;setTextIsSelectable(true);setTextColor(ink);textSize=13f
                setPadding(dp(16),dp(12),dp(16),dp(12));setBackgroundColor(surface)
            }
            AlertDialog.Builder(this)
                .setTitle("Provider copy summary (copy-only)")
                .setView(ScrollView(this).apply{addView(details)})
                .setPositiveButton("Done",null)
                .show()
            return
        }
        val remaining=(result.total-result.verified).coerceAtLeast(0)
        val jobPathSet=next.jobPaths.toHashSet()
        val newlyVerified=savedReceipts.filter{isDirectDriveReceipt(it) && it.isReadyForRemoval && (jobPathSet.isEmpty() || it.path in jobPathSet) && (next.lastAccount==null || it.account==next.lastAccount.id)}
        val report=buildString{
            append(next.stage).append('\n')
            if(accountEmail.isNotBlank())append("Google Drive account: ").append(accountEmail).append('\n')
            if(newlyVerified.isNotEmpty()){
                append("Server SHA-256 verified copies ready: ").append(newlyVerified.size).append(" (").append(bytes(newlyVerified.sumOf{it.bytes})).append(")\n")
            }
            if(remaining>0)append("Remaining in queue: ").append(remaining).append(" (resume anytime from Drive transfers)\n")
            if(result.blocker!=null)append("\nStopped early: ").append(result.blocker).append('\n')
            if(next.lastExtraNotes.isNotEmpty()){
                append("\nSkipped before transfer:\n")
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
        val details=TextView(this).apply{
            text=report;setTextIsSelectable(true);setTextColor(ink);textSize=13f
            setPadding(dp(16),dp(12),dp(16),dp(12));setBackgroundColor(surface)
        }
        val builder=AlertDialog.Builder(this)
            .setTitle(if(result.verified>0 && result.failed==0 && !result.cancelled)"Transfer verified (Server SHA-256)" else "Drive transfer results")
            .setView(ScrollView(this).apply{addView(details)})
        if(newlyVerified.isNotEmpty() && next.promptDeleteAfterVerify){
            builder.setNegativeButton("Keep local copies",null)
            builder.setPositiveButton("Review & delete local (${newlyVerified.size})"){_,_->confirmDriveRemoval(newlyVerified)}
        }else{
            if(newlyVerified.isNotEmpty()){
                builder.setNeutralButton("Remove local (${newlyVerified.size})…"){_,_->confirmDriveRemoval(newlyVerified)}
            }
            builder.setPositiveButton("Done",null)
        }
        builder.show()
    }
    private fun confirmDriveAccount(
        token:String,
        items:List<Recovery.Item>,
        promptDelete:Boolean=driveMoveModePref(),
        extraNotes:List<String> = emptyList()
    ){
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
                        append("Uploads continue in the background with live speed, ETA, and notification controls.")
                    }
                    val body=vertical().apply{setPadding(dp(16),dp(10),dp(16),dp(6));setBackgroundColor(surface)}
                    body.addView(label(msg,13,ink))
                    val mirrorBox=CheckBox(this).apply{
                        text="Organize under Drive folder '${DriveOffload.OFFLOAD_ROOT_FOLDER}' (mirror subfolders)"
                        isChecked=driveMirrorPref()
                        setTextColor(ink);buttonTintList=ColorStateList.valueOf(accent)
                        setPadding(0,dp(10),0,dp(4))
                    }
                    val moveBox=CheckBox(this).apply{
                        text="Prompt to delete local originals after SHA-256 verification"
                        isChecked=promptDelete
                        setTextColor(ink);buttonTintList=ColorStateList.valueOf(accent)
                        setPadding(0,dp(4),0,dp(4))
                    }
                    body.addView(mirrorBox)
                    body.addView(moveBox)
                    AlertDialog.Builder(this).setTitle("Upload to "+account.email)
                        .setView(ScrollView(this).apply{addView(body)})
                        .setNegativeButton("Cancel",null).setPositiveButton("Start transfer"){_,_->
                            val mirror=mirrorBox.isChecked
                            val moveAfter=moveBox.isChecked
                            setDriveMirrorPref(mirror)
                            setDriveMoveModePref(moveAfter)
                            uploadDrive(token,account,items,mirror,extraNotes,moveAfter)
                        }.show()
                }
            }catch(e:InterruptedException){throw e}
            catch(e:Exception){
                ui{handleDriveError(e,items,promptDelete)}
            }finally{activeDriveClient=null}
        }
    }
    private fun uploadDrive(
        token:String,
        account:DriveOffload.Account,
        items:List<Recovery.Item>,
        mirrorFolders:Boolean=driveMirrorPref(),
        extraNotes:List<String> = emptyList(),
        promptDelete:Boolean=driveMoveModePref()
    ){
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
                tokenRefresher={refreshDriveTokenSync()},
                promptDeleteAfterVerify=promptDelete
            )
        )
        if(!started){
            status.text=DriveTransferService.lastStartError ?: "A Drive transfer is already running"
        }
        openDrivePage()
    }
    private fun isDirectDriveReceipt(entry:OffloadJournal.Entry):Boolean =
        entry.account != DocumentOffload.COPY_ONLY_ACCOUNT_ID &&
            entry.account != "android_document_provider" &&
            !entry.remote.startsWith("content://")

    private fun resumePendingEntries(entries:List<OffloadJournal.Entry>){
        if(DriveTransferService.isRunning()){status.text="Drive transfer already in progress";openDrivePage();return}
        val apiPending=entries.filter{it.isPending && isDirectDriveReceipt(it)}
        if(apiPending.isEmpty()){status.text="No pending Direct Drive transfers to resume";return}
        if(!mutationReady())return
        val baseFallback=storageRoot().canonicalFile
        val fallbackItems=apiPending.map{Recovery.Item(File(baseFallback,it.path),it.path,it.bytes,it.modified)}
        driveAuthorize(fallbackItems=fallbackItems){token->
            runTask("Google Drive · preparing resume batch"){
                val client=DriveOffload(token,offloadJournal,tokenRefresher={refreshDriveTokenSync()})
                activeDriveClient=client
                try{
                    val account=client.account()
                    offloadJournal.saveAccount(account)
                    val matching=apiPending.filter{it.account==account.id}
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
                            uploadDrive(token,account,valid,driveMirrorPref(),rejected,driveMoveModePref())
                        }
                    }
                }catch(e:InterruptedException){throw e}
                catch(e:Exception){
                    ui{handleDriveError(e,fallbackItems,driveMoveModePref())}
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
                }catch(e:InterruptedException){throw e}
                catch(e:Exception){
                    ui{handleDriveError(e)}
                }finally{activeDriveClient=null}
            }
        }
    }
    private fun openRemoteReceiptCopy(entry:OffloadJournal.Entry){
        try{
            if(!isDirectDriveReceipt(entry)){
                val uri=Uri.parse(entry.remote)
                val mime=DocumentOffload.mimeTypeFor(File(entry.path))
                startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri,mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
            }else{
                startActivity(Intent(Intent.ACTION_VIEW,Uri.parse("https://drive.google.com/open?id="+Uri.encode(entry.remote))))
            }
        }catch(_:Exception){
            status.text="Unable to open saved remote copy directly; verify in Google Drive app"
        }
    }
    private fun drivePage(){
        val live=driveTransferState
        if(live.running){
            val liveCard=card()
            liveCard.background=round(raised,12,accent)
            val topRow=horizontal().apply{gravity=Gravity.CENTER_VERTICAL}
            val liveHeading=if(live.isPickerCopy){
                "Copying via "+live.accountEmail.ifBlank{"Document Picker"}+" · "+live.batchPercent+"% (copy-only)"
            }else{
                "Uploading to Google Drive · "+live.batchPercent+"%"
            }
            topRow.addView(label(liveHeading,15,accent,true),LinearLayout.LayoutParams(0,-2,1f))
            val rateInfo=live.rateAndEtaLabel(this)
            if(rateInfo.isNotEmpty())topRow.addView(label(rateInfo,12,ink,true))
            liveCard.addView(topRow)
            val sub=if(live.itemTotal>0L && (live.stage.startsWith("Transferring") || live.stage.startsWith("Copying"))){
                "File "+live.currentIndex+"/"+live.totalItems+" · "+live.currentFileName+" ("+bytes(live.itemSent)+" / "+bytes(live.itemTotal)+")"
            }else{
                "File "+live.currentIndex.coerceAtLeast(1)+"/"+live.totalItems.coerceAtLeast(1)+" · "+live.stage
            }
            liveCard.addView(label(sub,12,ink).apply{setPadding(0,dp(4),0,dp(6))})
            if(live.batchTotal>0L){
                liveCard.addView(label("Batch progress: "+bytes(live.batchSent)+" of "+bytes(live.batchTotal)+(if(live.accountEmail.isNotBlank())" · "+live.accountEmail else ""),11,muted).apply{setPadding(0,0,0,dp(6))})
            }
            if(live.isPickerCopy){
                liveCard.addView(label("Provider stream copy only · cloud upload completion is not verified and local originals remain kept.",11,muted).apply{setPadding(0,0,0,dp(6))})
            }
            val hashingBeforeBytes=live.batchSent==0L && (live.stage.contains("Preparing") || live.stage.contains("Starting") || live.stage.contains("SHA-256"))
            val bar=ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal).apply{
                max=100
                isIndeterminate=live.batchTotal==0L || hashingBeforeBytes
                if(!isIndeterminate)progress=live.batchPercent
                progressTintList=ColorStateList.valueOf(accent);progressBackgroundTintList=ColorStateList.valueOf(line)
                contentDescription=if(live.isPickerCopy)"Active provider copy progress" else "Active Drive batch progress"
            }
            liveCard.addView(bar,LinearLayout.LayoutParams(-1,dp(8)).apply{bottomMargin=dp(8)})
            liveCard.addView(button(if(live.isPickerCopy)"Stop copy" else "Pause transfer",false){DriveTransferService.requestPause()})
        }
        val directReceipts=receipts.filter(::isDirectDriveReceipt)
        val pending=directReceipts.filter{it.isPending}
        val failed=pending.filter{it.status==OffloadJournal.Status.FAILED}
        val ready=directReceipts.filter{it.isReadyForRemoval}
        val removedHistory=directReceipts.filter{it.removed}
        val summaryCard=card()
        summaryCard.addView(label("Transfer summary",15,ink,true))
        val accountLine=driveAccount?.let{a->"Google Drive account: "+a.email+(a.quotaAvailable?.let{" · "+bytes(it)+" Drive free"} ?: "")}
            ?: directReceipts.firstOrNull{it.accountEmail.isNotBlank()}?.let{"Recent Drive account: "+it.accountEmail}
            ?: "Ready · Direct Google Drive Cloud API (verified offload) & SAF copy-only export"
        summaryCard.addView(label(accountLine,12,muted).apply{setPadding(0,dp(3),0,dp(6))})
        summaryCard.addView(label(
            pending.size.toString()+" pending ("+bytes(pending.sumOf{it.bytes})+") · "+
                failed.size+" failed · "+
                ready.size+" server-verified ("+bytes(ready.sumOf{it.bytes})+") · "+
                removedHistory.size+" removed",
            12,ink
        ))
        summaryCard.addView(label("Transfers run in the background and never delete local originals automatically. Local removal requires independent Direct Google Drive API server SHA-256 verification.",11,muted).apply{setPadding(0,dp(5),0,0)})

        val topActions=mutableListOf<Pair<String,()->Unit>>()
        if(!live.running&&pending.isNotEmpty())topActions.add("Resume pending ("+pending.size+")" to {resumePendingEntries(pending)})
        if(!live.running&&ready.isNotEmpty())topActions.add("Review removals ("+ready.size+")" to {confirmDriveRemoval(ready)})
        if(topActions.isNotEmpty())row(*topActions.toTypedArray(),primary=true)

        val secondary=mutableListOf<Pair<String,()->Unit>>("Connect Direct API" to {showDriveReceipts()})
        if(selected.isNotEmpty()&&!live.running){
            secondary.add("Offload selected ("+selected.size+")" to {startOffload(selected.values.toList())})
        }
        if(removedHistory.isNotEmpty())secondary.add("Clear history ("+removedHistory.size+")" to {
            AlertDialog.Builder(this).setTitle("Clear removed history")
                .setMessage("Remove "+removedHistory.size+" already-deleted history entries from this list? Files on Google Drive are not affected.")
                .setNegativeButton("Cancel",null).setPositiveButton("Clear"){_,_->
                    browseWorker.submit{offloadJournal.clearRemoved();loadLocalReceipts(false)}
                }.show()
        })
        row(*secondary.toTypedArray())

        if(directReceipts.isEmpty()&&!live.running){
            message("No verified Drive transfers yet","Select files in Files, Largest, Search, or Cleanup and tap the gold Drive button on the bottom bar.")
            return
        }
        if(directReceipts.isEmpty())return
        section("Verified Drive transfers ("+directReceipts.size+")")
        directReceipts.take(limit).forEach{entry->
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
                entry.verified->"Server SHA-256 verified · local original kept"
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
                addCardBtn("Open in Drive"){openRemoteReceiptCopy(entry)}
                if(!entry.removed)addCardBtn("Delete local",dangerText=true){confirmDriveRemoval(listOf(entry))}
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
        if(directReceipts.size>limit)row("Show more" to {limit+=80;render(false)})
    }
    private fun confirmDriveRemoval(entries:List<OffloadJournal.Entry>){
        if(!mutationReady())return
        val eligible=entries.filter{it.isReadyForRemoval && isDirectDriveReceipt(it)}
        if(eligible.isEmpty()){status.text="No Direct Google Drive API verified copies awaiting local removal";return}
        val body=TextView(this).apply{
            text="Permanently delete the following local originals ONLY AFTER fresh Google Drive server metadata (exact byte size & server SHA-256) and local SHA-256 checks pass again:\n\n"+
                eligible.take(100).joinToString("\n"){it.path+" · "+bytes(it.bytes)}+
                (if(eligible.size>100)"\n…and "+(eligible.size-100)+" more" else "")
            setTextIsSelectable(true);setTextColor(ink);textSize=13f
            setPadding(dp(16),dp(12),dp(16),dp(12));setBackgroundColor(surface)
        }
        AlertDialog.Builder(this).setTitle("Delete "+eligible.size+" verified local file(s) · "+bytes(eligible.sumOf{it.bytes}))
            .setView(ScrollView(this).apply{addView(body)}).setNegativeButton("Keep local",null)
            .setPositiveButton("Verify & delete local"){_,_->
                driveAuthorize{token->removeVerifiedReceipts(token,eligible)}
            }.show()
    }
    private fun removeVerifiedReceipts(token:String,entries:List<OffloadJournal.Entry>){
        runTask("Verifying Google Drive server & local SHA-256 before deleting local original"){
            val apiEntries=entries.filter(::isDirectDriveReceipt)
            require(apiEntries.isNotEmpty()){"Local deletion requires Direct Google Drive API server verification"}
            val apiClient=DriveOffload(token,offloadJournal,tokenRefresher={refreshDriveTokenSync()})
            activeDriveClient=apiClient
            try{
                val connectedAccount=apiClient.account()
                offloadJournal.saveAccount(connectedAccount)
                val matchingApi=apiEntries.filter{it.account==connectedAccount.id}
                if(matchingApi.isEmpty()){
                    error("Connected as ${connectedAccount.email}, which does not match these receipts; no originals removed")
                }

                val skippedAccount=apiEntries.size-matchingApi.size
                val removed=HashSet<String>();val errors=ArrayList<String>();var logical=0L;var attempted=0
                if(skippedAccount>0)errors.add("$skippedAccount receipt(s) belong to another Google account and were skipped.")

                for(entry in matchingApi){
                    if(Thread.currentThread().isInterrupted||!granted())break
                    attempted++
                    update("Re-verifying server SHA-256 ($attempted/${matchingApi.size}) · ${entry.path}")
                    try{
                        val base=storageRoot().canonicalFile
                        val item=Recovery.Item(File(base,entry.path),entry.path,entry.bytes,entry.modified)
                        val change=apiClient.removeVerified(base,connectedAccount,item,entry)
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
                    driveAccount=connectedAccount
                    cancelSearch()
                    removed.forEach{selected.remove(it)}
                    localHits=localHits.filterNot{it.item.path in removed};contentMatches=contentMatches.filterNot{it.item.path in removed}
                    aiGroups=emptyList();cleanupGroups=emptyList();cleanupReviews.clear();openedGroup=null;duplicates=null
                    receipts=saved
                    invalidateBrowse();refreshCatalogView()
                    if(removed.isNotEmpty()&&!analyzing)scan(errors.isNotEmpty())
                    status.text=removed.size.toString()+" local files removed · "+bytes(logical)+" freed"
                    render(false)
                    val report=buildString{
                        append(status.text).append('\n')
                        append("Drive account: ").append(connectedAccount.email).append('\n')
                        val notAttempted=matchingApi.size-attempted
                        if(notAttempted>0)append("Not attempted: ").append(notAttempted).append('\n')
                        if(errors.isNotEmpty()){
                            append("\nRetained / warnings:\n")
                            append(errors.take(100).joinToString("\n"))
                            if(errors.size>100)append("\nAdditional warnings: ").append(errors.size-100)
                        }
                    }
                    val body=TextView(this).apply{
                        text=report;setTextIsSelectable(true);setTextColor(ink);textSize=13f
                        setPadding(dp(16),dp(12),dp(16),dp(12));setBackgroundColor(surface)
                    }
                    AlertDialog.Builder(this).setTitle("Verified local removal complete").setView(ScrollView(this).apply{addView(body)}).setPositiveButton("Done",null).show()
                }
            }catch(e:InterruptedException){throw e}
            catch(e:Exception){
                ui{handleDriveError(e)}
            }finally{
                activeDriveClient=null
            }
        }
    }
    private fun promptCreateFolder(parentRel:String,onCreated:(String)->Unit){
        if(!mutationReady())return
        val box=vertical().apply{setPadding(dp(16),dp(12),dp(16),dp(8));setBackgroundColor(surface)}
        box.addView(label("Location: "+(if(parentRel.isEmpty())"Internal storage" else "/$parentRel"),12,muted).apply{setPadding(0,0,0,dp(8))})
        val nameIn=styledInput("New folder name")
        box.addView(nameIn)
        val dlg=AlertDialog.Builder(this).setTitle("New folder").setView(box).setNegativeButton("Cancel",null).setPositiveButton("Create",null).create()
        dlg.show()
        dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener{
            try{
                val created=StorageToolkit.createFolder(storageRoot(),parentRel,nameIn.text.toString())
                dlg.dismiss()
                status.text="Created folder /$created"
                invalidateBrowse()
                onCreated(created)
            }catch(e:Exception){
                nameIn.error=e.message ?: "Could not create folder"
            }
        }
    }
    private fun promptRenameFile(item:Recovery.Item){
        if(!mutationReady())return
        val box=vertical().apply{setPadding(dp(16),dp(12),dp(16),dp(8));setBackgroundColor(surface)}
        box.addView(label(item.path,12,muted).apply{setPadding(0,0,0,dp(8))})
        val nameIn=styledInput("File name",item.file.name)
        box.addView(nameIn)
        val dlg=AlertDialog.Builder(this).setTitle("Rename file").setView(box).setNegativeButton("Cancel",null).setPositiveButton("Rename",null).create()
        dlg.show()
        dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener{
            val newName=nameIn.text.toString()
            try{StorageToolkit.validateSingleName(newName,"File name")}
            catch(e:Exception){nameIn.error=e.message;return@setOnClickListener}
            dlg.dismiss()
            runTask("Local · renaming file"){
                val change=StorageToolkit.renameFile(storageRoot(),item,newName)
                val dest=requireNotNull(change.destination)
                val interrupted=Thread.interrupted()
                try{files.recordChange(change)}finally{if(interrupted)Thread.currentThread().interrupt()}
                try{android.media.MediaScannerConnection.scanFile(this,arrayOf(change.source.file.absolutePath,dest.file.absolutePath),null,null)}catch(_:Exception){}
                ui{
                    if(selected.remove(item.path)!=null)selected[dest.path]=dest
                    localHits=localHits.map{if(it.item.path==item.path)it.copy(item=dest) else it}
                    contentMatches=contentMatches.map{if(it.item.path==item.path)it.copy(item=dest) else it}
                    invalidateBrowse();refreshCatalogView()
                    status.text="Renamed to ${dest.file.name}"
                    render(false)
                }
            }
        }
    }
    private fun showFileDetailsDialog(item:Recovery.Item){
        val box=vertical().apply{setPadding(dp(16),dp(12),dp(16),dp(12));setBackgroundColor(surface)}
        val mime=DocumentOffload.mimeTypeFor(item.file)
        val modStr=java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM,java.text.DateFormat.SHORT).format(java.util.Date(item.modified))
        val matchingReceipt=receipts.firstOrNull{it.path==item.path && it.bytes==item.bytes && it.modified==item.modified && it.verified}
        val infoText=buildString{
            append("Name: ").append(item.file.name).append('\n')
            append("Path: /").append(item.path).append('\n')
            append("Size: ").append(bytes(item.bytes)).append(" (").append("%,d".format(Locale.US,item.bytes)).append(" bytes)\n")
            append("Modified: ").append(modStr).append('\n')
            append("MIME type: ").append(mime).append('\n')
            if(matchingReceipt!=null){
                append("Drive status: Verified (").append(matchingReceipt.accountEmail.ifBlank{"Google Drive"}).append(")")
            }
        }
        box.addView(label(infoText,13,ink).apply{setTextIsSelectable(true)})
        val shaView=label(if(matchingReceipt!=null)"SHA-256: ${matchingReceipt.sha}" else "SHA-256: computing…",12,accent).apply{
            setPadding(0,dp(10),0,dp(8));setTextIsSelectable(true)
        }
        box.addView(shaView)
        var computedSha=matchingReceipt?.sha
        val copyShaBtn=button("Copy SHA-256",false){
            val sha=computedSha
            if(sha!=null)copyToClipboard("SHA-256",sha,"SHA-256 copied")
            else Toast.makeText(this,"SHA-256 still computing…",Toast.LENGTH_SHORT).show()
        }
        box.addView(copyShaBtn)
        var cancelledHash=false
        val dlg=AlertDialog.Builder(this).setTitle("File details").setView(ScrollView(this).apply{addView(box)})
            .setOnDismissListener{cancelledHash=true}
            .setPositiveButton("Close",null).create()
        dlg.show()
        if(computedSha==null){
            browseWorker.submit{
                try{
                    val sha=DriveOffload.hash(storageRoot().canonicalFile,item,{if(cancelledHash)throw InterruptedException()}){done,total->
                        if(total>0L){
                            val pct=((done*100L)/total).toInt().coerceIn(0,100)
                            ui{if(dlg.isShowing)shaView.text="SHA-256: computing ($pct%)…"}
                        }
                    }
                    ui{computedSha=sha;if(dlg.isShowing)shaView.text="SHA-256: $sha"}
                }catch(_:InterruptedException){}
                catch(e:Exception){ui{if(dlg.isShowing)shaView.text="SHA-256 unavailable: "+(e.message ?: e.javaClass.simpleName)}}
            }
        }
    }
    private fun selectionActions() {
        if(!mutationReady()||selected.isEmpty())return
        val items=selected.values.toList()
        val single=items.singleOrNull()
        val actions=mutableListOf<Pair<String,()->Unit>>(
            "Verified Google Drive offload…" to {startOffload(items)},
            "Copy via Document Picker (copy-only)…" to {startOffload(items,directPickerOnly=true)},
            "Move to folder…" to {pickScope(folder,"Move to"){destination->confirmMutation(items,destination)}}
        )
        if(single!=null){
            actions.add("Rename…" to {promptRenameFile(single)})
            actions.add("File details & SHA-256" to {showFileDetailsDialog(single)})
        }
        actions.add("Share copies" to {share(items)})
        AlertDialog.Builder(this).setTitle(items.size.toString()+" file"+(if(items.size==1)"" else "s")+" · "+bytes(items.sumOf{it.bytes}))
            .setItems(actions.map{it.first}.toTypedArray()){_,i->actions[i].second()}.show()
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
