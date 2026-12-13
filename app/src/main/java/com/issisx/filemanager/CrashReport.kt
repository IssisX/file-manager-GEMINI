package com.issisx.filemanager

import android.content.Context

/** Local-only, deliberately omits exception messages, file paths, queries and credentials. */
object CrashReport {
    @Volatile var operation="Startup"
    private var installed=false
    @Synchronized fun install(context:Context) {
        if(installed)return
        val prefs=context.applicationContext.getSharedPreferences("local_crash",Context.MODE_PRIVATE)
        val previous=Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread,error->
            try {
                val text=buildString {
                    append("File Manager ").append(context.packageName).append('\n')
                    append("Operation: ").append(operation).append('\n')
                    append("Exception: ").append(error.javaClass.name).append('\n')
                    var cause:Throwable?=error
                    repeat(4){
                        val current=cause ?: return@repeat
                        append(current.javaClass.name).append('\n')
                        current.stackTrace.take(24).forEach{append(it.className).append('.').append(it.methodName).append(':').append(it.lineNumber).append('\n')}
                        cause=current.cause?.takeIf{it!==current}
                    }
                }
                prefs.edit().putString("last",text.take(12000)).commit()
            }catch(_:Throwable){}
            finally {
                if(previous!=null)previous.uncaughtException(thread,error)
                else {android.os.Process.killProcess(android.os.Process.myPid());kotlin.system.exitProcess(10)}
            }
        }
        installed=true
    }
    fun last(context:Context):String?=context.getSharedPreferences("local_crash",Context.MODE_PRIVATE).getString("last",null)
}
