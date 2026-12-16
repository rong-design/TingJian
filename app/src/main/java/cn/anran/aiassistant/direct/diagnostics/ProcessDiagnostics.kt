package cn.anran.aiassistant.direct.diagnostics

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject

/** Never persist exception messages, paths, file names, arguments or system descriptions. */
internal object ProcessDiagnostics{
 private const val KEY="diagnostic_last_exception"
 fun install(app:Context){
  val next=Thread.getDefaultUncaughtExceptionHandler()?:return
  Thread.setDefaultUncaughtExceptionHandler{thread,error->
   try{
    val summary=describe(error)
    app.getSharedPreferences("settings",0).edit().putString(KEY,summary).commit()
   }catch(_:Throwable){}finally{next.uncaughtException(thread,error)}
  }
 }
 fun describe(error:Throwable):String{
  val root=generateSequence(error){it.cause}.take(8).last()
  val frames=root.stackTrace.filter{it.className.startsWith("cn.anran.aiassistant.direct.")}.take(5)
  return (root.javaClass.simpleName+" "+frames.joinToString(" "){it.className.substringAfterLast('.')+"."+it.methodName+"@"+it.lineNumber}).take(600)
 }
 fun snapshot(app:Context):JSONObject{
  val out=JSONObject()
  app.getSharedPreferences("settings",0).getString(KEY,null)?.takeIf{it.matches(Regex("[a-zA-Z0-9_$ .@<>-]{1,600}"))}?.let{out.put("last_exception",it)}
  if(Build.VERSION.SDK_INT>=30)runCatching{
   val exits=app.getSystemService(ActivityManager::class.java)?.getHistoricalProcessExitReasons(null,0,5).orEmpty()
   val since=app.getSharedPreferences("settings",0).getLong("diagnostic_since",0)
   out.put("recent_exit_reasons",JSONArray(exits.filter{it.timestamp>=since}.map{it.reason}))
  }
  return out
 }
}
