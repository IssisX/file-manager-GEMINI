package com.issisx.filemanager

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.Locale
import java.util.regex.Pattern
import java.security.MessageDigest

/** Read-only census; measures logical bytes, not allocated blocks. */
object Recovery {
    data class Item(val file:File,val path:String,val bytes:Long,val modified:Long)
    data class Snapshot(val root:File,val items:List<Item>,val skipped:Long,val elapsedMs:Long,val directories:List<String> = emptyList()) {
        val bytes get()=items.sumOf{it.bytes}
        fun folderTotals():List<Pair<String,Long>> = items.groupBy { it.path.substringBeforeLast('/', "(root)") }
            .map { (path,files)->path to files.sumOf { it.bytes } }.sortedByDescending { it.second }
    }
    data class Copies(val digest:String,val members:List<Item>) {
        val potentialBytes get()=members.first().bytes*(members.size-1)
    }
    data class DuplicateScan(val groups:List<Copies>,val unreadable:Int,val hashedBytes:Long,val elapsedMs:Long)
    private fun active() { if(Thread.currentThread().isInterrupted) throw InterruptedException("Cancelled") }
    data class Directory(val folders:List<String>,val items:List<Item>,val skipped:Long,val uncertain:Set<String> = emptySet())
    data class NameSearch(val items:List<Item>,val matched:Long,val visited:Long,val skipped:Long,val elapsedMs:Long)
    private fun protected(path:String)=path=="Android/data" || path.startsWith("Android/data/") ||
        path=="Android/obb" || path.startsWith("Android/obb/")
    private fun attrs(file:File)=Files.readAttributes(file.toPath(),BasicFileAttributes::class.java,LinkOption.NOFOLLOW_LINKS)
    private fun item(file:File,path:String,a:BasicFileAttributes)=Item(file,path,a.size(),a.lastModifiedTime().toMillis())
    /** Only reads direct children; no recursive census is required to browse. */
    fun list(root:File,path:String):Directory {
        val base=root.canonicalFile
        val target=File(base,path)
        require(!protected(path) && target.canonicalFile==target.absoluteFile &&
            (target==base || target.path.startsWith(base.path+File.separator))) { "Folder unavailable" }
        val children=target.listFiles() ?: error("Cannot read folder")
        val folders=mutableListOf<String>()
        val files=mutableListOf<Item>()
        var skipped=0L
        val uncertain=mutableSetOf<String>()
        for(file in children) {
            active()
            val relative=if(path.isEmpty())file.name else path+"/"+file.name
            if(protected(relative)){skipped++;continue}
            try {
                val a=attrs(file)
                if(a.isDirectory)folders.add(relative)
                else if(a.isRegularFile)files.add(item(file,relative,a))
                else skipped++
            } catch(e:java.io.IOException){skipped++;uncertain.add(relative)} catch(e:SecurityException){skipped++;uncertain.add(relative)}
        }
        return Directory(folders,files,skipped,uncertain)
    }
    private fun walk(root:File, startPath:String="", recursive:Boolean=true, onDirectory:(String)->Unit={}, onFile:(Item)->Unit,
        progress:(Long,Long)->Unit={_,_->}):Pair<Long,Long> {
        val base=root.canonicalFile
        val initial=File(base,startPath)
        require(!protected(startPath) && initial.canonicalFile==initial.absoluteFile &&
            (initial==base || initial.path.startsWith(base.path+File.separator))) { "Folder unavailable" }
        val pending=ArrayDeque<Pair<File,String>>();pending.add(initial to startPath)
        var skipped=0L;var visited=0L;var last=System.nanoTime()
        while(pending.isNotEmpty()) {
            active()
            val (directory,path)=pending.removeFirst()
            val children=directory.listFiles()
            if(children==null){skipped++;continue}
            for(file in children) {
                active()
                val relative=if(path.isEmpty())file.name else path+"/"+file.name
                if(protected(relative)){skipped++;continue}
                try {
                    val a=attrs(file)
                    if(a.isDirectory){onDirectory(relative);if(recursive)pending.add(file to relative)}
                    else if(a.isRegularFile){onFile(item(file,relative,a));visited++}
                    else skipped++
                } catch(e:java.io.IOException){skipped++} catch(e:SecurityException){skipped++}
                val now=System.nanoTime()
                if(now-last>=250_000_000L){progress(visited,skipped);last=now}
            }
        }
        progress(visited,skipped)
        return visited to skipped
    }
    fun scan(root:File,progress:(String)->Unit={}):Snapshot {
        val start=System.nanoTime()
        val canonical=root.canonicalFile
        val items=mutableListOf<Item>()
        val directories=mutableListOf<String>()
        val (_,skipped)=walk(canonical,onDirectory={directories.add(it)},onFile={items.add(it)},
            progress={count,_->progress("Storage analysis · "+count+" files")})
        return Snapshot(canonical,items,skipped,(System.nanoTime()-start)/1_000_000,directories)
    }
    data class SearchScope(val folder:String="",val recursive:Boolean=true) {
        fun includes(path:String):Boolean {
            val relative=if(folder.isEmpty())path else {
                if(!path.startsWith(folder+"/"))return false
                path.substring(folder.length+1)
            }
            return relative.isNotEmpty() && (recursive || !relative.contains('/'))
        }
        fun relative(path:String):String = if(folder.isEmpty())path else path.substring(folder.length+1)
    }
    enum class SortOrder(val label:String) {
        RELEVANCE("Relevance / discovery"),
        NAME_ASC("Name A–Z"), NAME_DESC("Name Z–A"),
        SIZE_DESC("Largest first"), SIZE_ASC("Smallest first"),
        DATE_DESC("Newest first"), DATE_ASC("Oldest first"),
        TYPE_ASC("File type"), PATH_ASC("Folder path");
        fun <T> sorted(values:List<T>,item:(T)->Item):List<T> {
            if(this==RELEVANCE)return values.toList()
            val name=compareBy<T>{item(it).file.name.lowercase(Locale.ROOT)}
            val path=compareBy<T>{item(it).path.lowercase(Locale.ROOT)}
            val tie=name.then(path).thenBy{item(it).path}
            val order=when(this) {
                NAME_ASC->tie
                NAME_DESC->name.reversed().then(path).thenBy{item(it).path}
                SIZE_DESC->compareByDescending<T>{item(it).bytes}.then(tie)
                SIZE_ASC->compareBy<T>{item(it).bytes}.then(tie)
                DATE_DESC->compareByDescending<T>{item(it).modified}.then(tie)
                DATE_ASC->compareBy<T>{item(it).modified}.then(tie)
                TYPE_ASC->compareBy<T>{item(it).file.extension.lowercase(Locale.ROOT)}.then(tie)
                PATH_ASC->path.thenBy{item(it).path}
                RELEVANCE->tie
            }
            return values.sortedWith(order)
        }
    }
    /** Case-insensitive shell-style globs. Slash selects relative-path matching. */
    class NamePattern(val expression:String) {
        val wildcard=expression.any{it=='*'||it=='?'}
        private val term=expression.trim().removePrefix("/")
        private val usePath=term.contains('/')
        private val regex:Pattern?=if(wildcard) {
            val out=StringBuilder("^")
            var i=0
            while(i<term.length) {
                when(term[i]) {
                    '*' -> {
                        if(i+1<term.length && term[i+1]=='*') {
                            while(i+1<term.length && term[i+1]=='*')i++
                            if(i+1<term.length && term[i+1]=='/') {out.append("(?:.*/)?");i++}
                            else out.append(".*")
                        } else out.append("[^/]*")
                    }
                    '?' -> out.append("[^/]")
                    else -> out.append(Pattern.quote(term[i].toString()))
                }
                i++
            }
            Pattern.compile(out.append('$').toString(),Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE or Pattern.DOTALL)
        } else null
        fun matches(path:String):Boolean {
            val value=if(usePath)path else path.substringAfterLast('/')
            return regex?.matcher(value)?.matches() ?: path.contains(term,ignoreCase=true)
        }
    }
    /** Streams first results and reports exact match count, retaining only a bounded display set. */
    fun searchNames(root:File,expression:String,limit:Int=5000,startPath:String="",recursive:Boolean=true,
        progress:(List<Item>,Long,Long,Long)->Unit={_,_,_,_->}):NameSearch {
        require(expression.isNotBlank() && expression.length<=512 && limit>0){"Invalid search pattern"}
        val start=System.nanoTime()
        val pattern=NamePattern(expression)
        val items=mutableListOf<Item>()
        val batch=mutableListOf<Item>()
        var matched=0L
        val scope=SearchScope(startPath,recursive)
        val (visited,skipped)=walk(root,startPath,recursive,onFile={f->
            if(pattern.matches(scope.relative(f.path))){
                matched++
                if(items.size<limit){items.add(f);batch.add(f)}
            }
        },progress={count,missing->
            progress(batch.toList(),matched,count,missing);batch.clear()
        })
        return NameSearch(items,matched,visited,skipped,(System.nanoTime()-start)/1_000_000)
    }
    fun unchanged(item:Item):Boolean = try {
        val a=attrs(item.file)
        a.isRegularFile && a.size()==item.bytes && a.lastModifiedTime().toMillis()==item.modified
    } catch(e:Exception){false}
    private fun digest(item:Item):String {
        require(unchanged(item)) { "File changed since scan" }
        val md=MessageDigest.getInstance("SHA-256")
        var read=0L
        item.file.inputStream().buffered().use { input ->
            val buffer=ByteArray(256*1024)
            while(true) {
                active(); val n=input.read(buffer); if(n<0) break
                md.update(buffer,0,n); read+=n
            }
        }
        require(read==item.bytes && unchanged(item)) { "File changed while hashing" }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
    fun duplicates(snapshot:Snapshot,minBytes:Long=1024L*1024,progress:(String)->Unit={}):DuplicateScan {
        val start=System.nanoTime()
        val candidates=snapshot.items.filter{it.bytes>=minBytes}.groupBy{it.bytes}.values.filter{it.size>1}.flatten()
        val hashes=mutableMapOf<Pair<Long,String>,MutableList<Item>>()
        var unreadable=0; var hashed=0L
        candidates.forEachIndexed { i,item ->
            active()
            progress("Hashing "+(i+1)+"/"+candidates.size+" · "+item.path)
            try {
                val key=item.bytes to digest(item)
                hashes.getOrPut(key){mutableListOf()}.add(item); hashed+=item.bytes
            } catch(e:InterruptedException) { throw e }
            catch(e:Exception) { unreadable++ }
        }
        val groups=hashes.entries.filter{it.value.size>1}.map{Copies(it.key.second,it.value.sortedBy{f->f.path})}
            .sortedByDescending{it.potentialBytes}
        return DuplicateScan(groups,unreadable,hashed,(System.nanoTime()-start)/1_000_000)
    }
}
