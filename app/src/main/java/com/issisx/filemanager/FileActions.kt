package com.issisx.filemanager

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes

/** File actions are explicit user decisions, never model commands. No overwrite. */
object FileActions {
    data class Change(val source:Recovery.Item,val destination:Recovery.Item?)
    private fun active() {
        if(Thread.currentThread().isInterrupted)throw InterruptedException("Cancelled")
    }
    private fun resolve(root:File,path:String):File {
        require(!path.startsWith("/") && path.split('/').none{it=="."||it==".."} &&
            (path.isEmpty()||path.split('/').none{it.isEmpty()})){"Invalid relative path"}
        require(path!="Android/data"&&!path.startsWith("Android/data/")&&
            path!="Android/obb"&&!path.startsWith("Android/obb/")){"Protected location"}
        val result=File(root,path).absoluteFile
        require(result.canonicalFile==result && (result==root||result.path.startsWith(root.path+File.separator))){"Unsafe or redirected path"}
        return result
    }
    private fun read(file:File,path:String):Recovery.Item {
        val attrs=Files.readAttributes(file.toPath(),BasicFileAttributes::class.java,LinkOption.NOFOLLOW_LINKS)
        require(attrs.isRegularFile){"Not a regular file"}
        return Recovery.Item(file,path,attrs.size(),attrs.lastModifiedTime().toMillis())
    }
    fun currentSource(root:File,expected:Recovery.Item):Recovery.Item {
        active()
        val file=resolve(root.canonicalFile,expected.path)
        require(file==expected.file.absoluteFile){"Source path mismatch"}
        return read(file,expected.path)
    }
    fun validatedSource(root:File,expected:Recovery.Item):File {
        val current=currentSource(root,expected)
        require(current.bytes==expected.bytes&&current.modified==expected.modified){"File changed; refresh and review again"}
        return current.file
    }
    fun delete(root:File,expected:Recovery.Item):Change {
        val base=root.canonicalFile
        val file=validatedSource(base,expected)
        Files.delete(file.toPath())
        return Change(expected,null)
    }
    fun move(root:File,expected:Recovery.Item,directory:String):Change {
        val base=root.canonicalFile
        val from=validatedSource(base,expected)
        val targetDir=resolve(base,directory)
        require(targetDir.isDirectory){"Destination folder unavailable"}
        val path=if(directory.isEmpty())from.name else "$directory/"+from.name
        val target=resolve(base,path)
        require(target!=from){"Already in destination"}
        require(!Files.exists(target.toPath(),LinkOption.NOFOLLOW_LINKS)){"Destination already exists"}
        // No REPLACE_EXISTING and no ATOMIC_MOVE (which permits replacement on some providers).
        Files.move(from.toPath(),target.toPath())
        // A successful move retains the same file's metadata on this shared volume.
        // Reconciliation independently reads the destination after the operation.
        return Change(expected,Recovery.Item(target,path,expected.bytes,expected.modified))
    }
}
