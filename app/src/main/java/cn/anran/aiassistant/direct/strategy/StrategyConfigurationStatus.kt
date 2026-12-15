package cn.anran.aiassistant.direct.strategy

internal data class StrategyConfigurationStatus(val revision:Long,val hasStoredConfiguration:Boolean,val recovering:Boolean){
 fun label(awaitingStream:Boolean):String=when {
  recovering->"本机恢复配置 v$revision，尚未保存"
  !hasStoredConfiguration->"本机默认配置 v$revision"
  awaitingStream->"本机配置 v$revision 已保存，待新语音流确认"
  else->"本机配置 v$revision 已保存"
 }
}
