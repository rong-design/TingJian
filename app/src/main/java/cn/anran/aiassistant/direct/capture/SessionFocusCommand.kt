package cn.anran.aiassistant.direct.capture

/** Parse only a direct command from an already authorised, verified assistant turn. */
internal object SessionFocusCommand {
    private val set=Regex("""^(?:小听小听[，, ]*)?(?:请|帮我|请帮我)?(?:本次|这次|本场|接下来)?[，, ]*(?:重点关注|特别留意|重点留意|特别关注|把重点放在|关注)[：:，, ]*(.{1,160})$""")
    fun parse(input:String):String?{
        val text=input.trim().trimEnd('。','！','!','.')
        if(text in setOf("取消本场关注","清除本场关注","取消本次重点关注","恢复自动关注"))return ""
        if(listOf("什么","怎样","为何","如何","为什么","是否").any(text::contains)||text.any{it in "？?\n\r"}||text.endsWith("吗")||text.endsWith("呢"))return null
        return set.matchEntire(text)?.groupValues?.get(1)?.trim()?.takeIf{it.any(Char::isLetterOrDigit)}
    }
}
