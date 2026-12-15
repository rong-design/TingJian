package cn.anran.aiassistant.direct.maintenance
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
/** Bounded UTF-8 NDJSON; no readLine allocation controlled by an untrusted file. */
object BoundedLines {
 fun each(file:File,consume:(String)->Unit){file.inputStream().use{input->val buffer=ByteArray(65536);val line=java.io.ByteArrayOutputStream()
  fun emit(){require(line.size()>0);val decoder=Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT);consume(decoder.decode(ByteBuffer.wrap(line.toByteArray())).toString());line.reset()}
  while(true){val size=input.read(buffer);if(size<0)break;for(i in 0 until size){if(buffer[i]==10.toByte())emit()else{require(line.size()<1024*1024);line.write(buffer[i].toInt())}}};if(line.size()>0)emit()
 }}
}
