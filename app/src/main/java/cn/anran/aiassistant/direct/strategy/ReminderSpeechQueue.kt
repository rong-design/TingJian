package cn.anran.aiassistant.direct.strategy

import cn.anran.aiassistant.direct.capture.OutputPolicy

/** Per-process speech offers only. A service restart never replays a previously audible reminder. */
internal class ReminderSpeechQueue<T> {
    data class Offer<T>(val id:String,val expires:Long,val priority:Int,val urgentRule:Boolean,val value:T)
    private val pending=linkedMapOf<String,Offer<T>>()
    val isEmpty get()=pending.isEmpty()
    fun hasUrgent(now:Long)=pending.values.any{it.urgentRule&&it.expires>now}
    fun clear()=pending.clear()
    fun snapshot()=pending.values.toList()
    fun remove(offer:Offer<T>):Boolean {
        if(pending[offer.id]!==offer)return false
        pending.remove(offer.id)
        return true
    }
    fun withdrawAfterCheck(snapshot:List<Offer<T>>,active:Set<String>?):List<Offer<T>> {
        if(active==null)return emptyList()
        return snapshot.filter{it.id !in active&&remove(it)}
    }
    /** Warm one phrase while speech continues. An explicitly urgent rule may warm ahead of it. */
    fun takeForPreparation(prepared:(T)->Boolean):Offer<T>? {
        val waiting=pending.values.filter{prepared(it.value)}
        val next=pending.values.filter{!prepared(it.value) && (waiting.isEmpty() || it.urgentRule && waiting.none{p->p.urgentRule})}
            .maxByOrNull{it.priority}?:return null
        return pending.remove(next.id)
    }
    fun add(offer:Offer<T>):Offer<T>? {
        if (offer.id in pending) return null
        pending[offer.id]=offer
        if (pending.size<=32) return null
        val dropped=pending.values.minBy { it.priority }
        return pending.remove(dropped.id)
    }
    fun expire(now:Long,onExpiry:(Offer<T>)->Unit) {
        val iterator=pending.values.iterator()
        while(iterator.hasNext()) {
            val item=iterator.next()
            if(now>=item.expires){iterator.remove();onExpiry(item)}
        }
    }
    fun take(now:Long,quietFor:Long,onExpiry:(Offer<T>)->Unit):Offer<T>? {
        expire(now,onExpiry)
        val ready=pending.values.filter { quietFor>=OutputPolicy.speechPauseMs(it.urgentRule) }
            .maxByOrNull { it.priority } ?: return null
        return pending.remove(ready.id)
    }
}
