package com.issisx.filemanager

import java.util.Locale

/** Disjoint metadata-based candidates, not claims that files are obsolete or safe to delete. */
object Cleanup {
    data class Group(val title:String,val reason:String,val members:List<Recovery.Item>) {
        val bytes:Long get()=members.sumOf{it.bytes}
    }
    fun rank(items:List<Recovery.Item>,now:Long=System.currentTimeMillis()):List<Group> {
        val groups=linkedMapOf<String,MutableList<Recovery.Item>>()
        val reasons=mutableMapOf<String,String>()
        val old=now-180L*24*60*60*1000
        val archives=setOf("zip","rar","7z","tar","gz","xz","bz2","iso","zst")
        val media=setOf("mp4","mkv","mov","avi","webm","m4v","mp3","wav","flac","jpg","jpeg","png","heic","webp","dng")
        for(f in items) {
            if(Thread.currentThread().isInterrupted)throw InterruptedException()
            if(f.bytes<=0)continue
            val name=f.file.name.lowercase(Locale.ROOT)
            val ext=f.file.extension.lowercase(Locale.ROOT)
            val path=f.path.lowercase(Locale.ROOT)
            val parent=f.path.substringBeforeLast('/',"Internal storage")
            val segments=path.split('/')
            val generated=segments.dropLast(1).indexOfFirst{it in setOf("node_modules","__pycache__",".gradle",".cache","build","dist","target")}
            val project=if(generated>=0)f.path.split('/').take(generated+1).joinToString("/") else ""
            val (title,reason)=when {
                generated>=0->"Generated-looking data · "+project to "Directory name resembles build output, dependency or cache storage. Verify project dependencies and reproducibility; never assume it can be deleted."
                ext in setOf("apk","apks","xapk","aab")->"Installation packages" to "Installer files may be candidates for archival or removal; installed-app state and future need are not verified."
                ext in setOf("bak","backup","old")||name.endsWith(".backup.zip")->"Backup-like files · "+parent to "Filename suggests a backup or older revision, not proof of redundancy."
                ext in archives->"Archives · "+parent to "Compressed packages can contain entire projects or backups. Inspect contents before deciding; no extraction or duplicate claim."
                path.startsWith("download/")&&f.modified in 1 until old->"Older downloads · "+parent to "Modified over 180 days ago; last access and importance are unknown."
                ext in media&&f.bytes>=10L*1024*1024->"Large media · "+parent to "Large media may be suitable for verified cloud archival; preserve original quality."
                f.bytes>=100L*1024*1024->"Large files · "+parent to "High individual storage cost; inspect purpose and dependencies."
                else->"Other files · "+f.path.substringBefore('/',"Internal storage") to "Remaining cataloged files grouped by top-level location. Review purpose before moving or removing."
            }
            groups.getOrPut(title){mutableListOf()}.add(f)
            reasons[title]=reason
        }
        return groups.map{(title,members)->Group(title,reasons.getValue(title),members.sortedByDescending{it.bytes})}
            .sortedWith(compareByDescending<Group>{it.bytes}.thenBy{it.title})
    }
}
