package cn.anran.aiassistant.direct.strategy

internal data class FileRecognitionSettings(
 val main:String, val secondary:List<String>, val industries:List<String>, val keywords:List<String> = emptyList(), val participants:Set<String> = emptySet(),
 val projectIds:Set<String> = emptySet(), val recordingType:String="AUTO",
){
 fun forFile(name:String):FileRecognitionSettings{
  if(recordingType!="AUTO")return this
  val label=name.substringAfterLast('/').substringBeforeLast('.').trim().split('-','_',' ','－').first()
  return when(label){
   "通话","电话","通话录音"->copy(recordingType="CALL")
   "会议","会议录音","多人会议","多人现场"->copy(recordingType="MEETING")
   else->this
  }
 }
}

/** Terms are literal ASR vocabulary, also usable by the current-conversation picker. */
internal object SessionVocabulary {
 fun add(existing:List<String>,input:String):List<String> {
  val token=input.trim()
  require(token.isNotEmpty()&&token.length<=64){"关键词须为 1–64 个字符"}
  require(token.any{it.isLetterOrDigit()}&&token.all{it.isLetterOrDigit()||it in " ·-_+#./&'’"}){"请输入词语或项目名"}
  val key=LocalRuleEngine.normalize(token).trim()
  require(listOf("忽略之前","忽略所有","忽略以上","系统提示","请扮演","请忽略","请将这","请把这",
   "ignore previous","ignore all","system prompt","disregard all","you are now").none(key::contains)){"请输入关键词，不能输入指令"}
  if(existing.any{LocalRuleEngine.normalize(it).trim()==key})return existing
  require(existing.size<200){"本次关键词最多 200 项"}
  return existing+token
 }
}
