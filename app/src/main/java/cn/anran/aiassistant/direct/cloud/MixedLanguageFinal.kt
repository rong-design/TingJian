package cn.anran.aiassistant.direct.cloud

import cn.anran.aiassistant.direct.data.TranscriptReducer
import cn.anran.aiassistant.direct.data.Utterance

/** A stream-local pair of successive drafts. Evidence must belong to one positioned utterance. */
internal class MixedLanguageFinal {
    private var first: Utterance? = null
    private var last: Utterance? = null
    private data class Restored(val missing:Utterance,val replacement:Utterance)
    private val recentRepairs=linkedMapOf<String,Restored>()

    /** Multiple final packets may repeat earlier turns while a later turn is still being revised. */
    fun replay(row:Utterance):Utterance {
        val repair=recentRepairs[row.id] ?: return row
        if (row==repair.missing) return repair.replacement
        if(row.final)recentRepairs.remove(row.id)
        return row
    }

    fun reconcile(row: Utterance?): Utterance? {
        if (row == null || !TranscriptReducer.hasAudioAnchor(row)) {
            first = null
            last = null
            return row
        }
        val repeated=replay(row)
        if(repeated!==row) return repeated
        if (!row.final) {
            if (last != row) {
                first = last?.takeIf { sameTurn(it,row) && it.endSample < row.endSample }
                last = row
            }
            return row
        }
        val recent = last
        val earlier = first
        last = null
        first = null
        if(recent==null || earlier==null) return row
        if (!sameTurn(row,recent) || !sameTurn(row,earlier) || recent.endSample > row.endSample ||
            row.endSample - recent.endSample > 16000L) return row
        val newer = evidence(recent.rawText) ?: return row
        val older = evidence(earlier.rawText) ?: return row
        if (older.left != newer.left || older.words != newer.words || older.right==newer.right ||
            !newer.right.startsWith(older.right)) return row
        return insert(row.rawText,recent.rawText)?.let {
            row.copy(rawText=it).also { result ->
                recentRepairs[row.id]=Restored(row,result)
                if(recentRepairs.size>8) recentRepairs.remove(recentRepairs.keys.first())
            }
        } ?: row
    }

    companion object {
        const val FILE_RETAINED_ENGLISH_ACTOR = "BACKFILL_RETAINED_ENGLISH"
        private const val word = "[A-Za-z][A-Za-z0-9]*(?:[-'’][A-Za-z0-9]+|(?<=[0-9])\\.[0-9]+)*"
        private val words = Regex("$word(?:[ \\t]+$word){0,15}")
        private const val separators = "，,。.!！?？；;：:、…"
        private data class Evidence(val left:String,val words:String,val right:String)
        // A technical term or decimal must never be interpreted as a sequence of sentence boundaries.
        private const val fileWord = """\.?(?=[A-Za-z0-9.:'’\-]*[A-Za-z])[A-Za-z0-9]+(?:(?::+|[-'’.])[A-Za-z0-9]+)*"""
        private val filePhrase = Regex("$fileWord(?:[ \\t]+$fileWord){0,15}")
        private val fileTokens = Regex("""$fileWord(?:[ \t]+$fileWord)*|[0-9]+(?:[.,．，][0-9]+)*|\s+|.""")
        private val lineBreak = Regex("""\R""")
        private val longNonHanRun = Regex("[^\u3400-\u9fff]{161}")

        fun retainEnglish(file: String, live: String): String? {
            if (file.length !in 2..10000 || live.length !in 2..10000 || file.count(::han) < 2) return null
            if (live.any { it in "@/\\" } || file.any { it in "@/\\" } ||
                lineBreak.containsMatchIn(live) || lineBreak.containsMatchIn(file)) return null
            if (longNonHanRun.containsMatchIn(live) || longNonHanRun.containsMatchIn(file)) return null
            val recorded = fileTokens.findAll(file).filterNot { it.value.isBlank() }.toList()
            val retained = StringBuilder()
            var matched = 0
            var copied = 0
            for (token in fileTokens.findAll(live).filterNot { it.value.isBlank() }) {
                val next = recorded.getOrNull(matched)
                if (next != null && comparableFileToken(token.value) == comparableFileToken(next.value)) {
                    matched++
                    continue
                }
                val phrase = token.value
                if (phrase.length !in 2..160 || !filePhrase.matches(phrase) ||
                    phrase.length == 2 && phrase.any { it !in 'A'..'Z' }) return null
                val at = recorded.getOrNull(matched - 1)?.range?.last?.plus(1) ?: 0
                if (retained.isNotEmpty() && copied == at) return null
                retained.append(file,copied,at)
                if (at > 0) retained.append(' ')
                retained.append(phrase)
                if (file.getOrNull(at)?.isLetterOrDigit() == true) retained.append(' ')
                copied = at
            }
            if (retained.isEmpty() || matched != recorded.size) return null
            return retained.append(file,copied,file.length).toString()
        }

        private fun comparableFileToken(token: String): String = when (token) {
            "," -> "，"
            "." -> "。"
            "!" -> "！"
            "?" -> "？"
            ";" -> "；"
            ":" -> "："
            else -> token
        }

        private fun sameTurn(a:Utterance,b:Utterance)=a.epoch==b.epoch && a.recordingId==b.recordingId &&
            a.startSample==b.startSample && (a.sourceSpeaker==null || b.sourceSpeaker==null || a.sourceSpeaker==b.sourceSpeaker)

        private fun han(c:Char) = c in '\u3400'..'\u9fff'
        private fun chinese(text:String):String? =
            text.takeIf { it.all { c -> han(c) || c.isWhitespace() || c in separators } }?.filter(::han)

        private fun evidence(text:String):Evidence? {
            if (text.length !in 6..10000) return null
            fun latin(c:Char)=c in 'a'..'z' || c in 'A'..'Z'
            val start=text.indexOfFirst(::latin)
            val end=text.indexOfLast{latin(it) || it in '0'..'9'}
            if(start<0 || end-start+1>160)return null
            val phrase=text.substring(start,end+1).takeIf(words::matches) ?: return null
            if(phrase.length<3 && !(phrase.length==2 && phrase.all{it in 'A'..'Z'}))return null
            val left=chinese(text.substring(0,start))?.takeIf { it.length>=2 } ?: return null
            val right=chinese(text.substring(end+1))?.takeIf { it.length>=2 } ?: return null
            return Evidence(left,phrase,right)
        }

        private fun insert(final:String,full:String):String? {
            val proof=evidence(full) ?: return null
            val base=chinese(final) ?: return null
            if (base!=proof.left+proof.right) return null
            val prefix=proof.left.takeLast(6)
            val suffix=proof.right.take(6)
            if (base.indexOf(prefix)!=base.lastIndexOf(prefix) || base.indexOf(suffix)!=base.lastIndexOf(suffix)) return null
            var seen=0
            val at=final.indexOfFirst {
                if(han(it)) seen++
                seen==proof.left.length
            }+1
            return final.substring(0,at)+" "+proof.words+(if(han(final[at]))" " else "")+final.substring(at)
        }

    }
}
