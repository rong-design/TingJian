package cn.anran.aiassistant.direct.strategy

import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** One producer and one speech worker per answer. The stream reader caps all text at 1,200 characters. */
internal class WakeReplySentences {
    private val pending = LinkedBlockingQueue<String>()
    private var ended = false
    @Volatile var cancelled = false
        private set

    @Synchronized fun offer(text: String) {
        if (!ended && text.isNotBlank()) pending.add(text)
    }
    @Synchronized fun finish() {
        if (!ended) { ended = true; pending.add("") }
    }
    @Synchronized fun cancel() {
        cancelled = true
        ended = true
        pending.clear()
        pending.add("")
    }

    fun sentences(onIdle: () -> Unit = {}, eligible: () -> Boolean): Sequence<String> = sequence {
        while (!cancelled && eligible()) {
            val text = pending.poll(100, TimeUnit.MILLISECONDS)
            if (text == null) {
                if (!cancelled && eligible()) onIdle()
                continue
            }
            if (text.isEmpty() || cancelled || !eligible()) break
            yield(text)
        }
    }
}
