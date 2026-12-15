package cn.anran.aiassistant.direct.capture

/** All times belong to one boot's elapsedRealtime clock. No cloud event resets it. */
class SessionPolicy(val silenceMs: Long=120000L,val automaticEnd:Boolean=true) {
 init {require(silenceMs>0)}
 private var lastSpeech: Long?=null
 private var paused=false
 @Synchronized fun begin(now: Long){require(now>=0);lastSpeech=now;paused=false}
 @Synchronized fun pause(){paused=true}
 @Synchronized fun resume(now: Long){begin(now)}
 @Synchronized fun speech(now: Long){if(!paused&&now>=0&&(lastSpeech==null||now>=lastSpeech!!))lastSpeech=now}
 @Synchronized fun shouldEnd(now: Long): Boolean = automaticEnd && !paused && lastSpeech?.let {now>=it && now-it>=silenceMs}==true
 @Synchronized fun clear(){lastSpeech=null;paused=false}
}

object SilenceSettingsPolicy {
 const val DEFAULT_MS=120000L
 fun normalized(value:Long)=value.takeIf{it in 1000..3600000}?:DEFAULT_MS
 fun seconds(text:String)=text.trim().toLongOrNull()?.takeIf{it in 1..3600}?.times(1000)
}

class PreRoll(seconds: Int=2) {
 private val samples=ShortArray(seconds.also {require(it in 0..5)}*16000)
 private var next=0;private var size=0
 fun append(frame: ShortArray){if(samples.isEmpty())return;frame.forEach {samples[next]=it;next=(next+1)%samples.size;size=(size+1).coerceAtMost(samples.size)}}
 // With recording pre-roll enabled, never start on a stale result whose speech
 // interval has already fallen outside the user-selected buffer.
 fun retainsVote(lag:Long)=lag>=0 && (samples.isEmpty() || lag+12*320<=size)
 fun take(): ShortArray {val result=ShortArray(size){samples[(next-size+samples.size+it)%samples.size]};clear();return result}
 fun clear(){samples.fill(0);next=0;size=0}
}
