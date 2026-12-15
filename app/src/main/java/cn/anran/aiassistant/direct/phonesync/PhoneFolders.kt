package cn.anran.aiassistant.direct.phonesync

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import cn.anran.aiassistant.direct.maintenance.OperationGate
import java.util.UUID

/** No persisted write grant, document path conversion, recursive access or system-file changes. */
internal object PhoneFolders {
    fun label(folder:SyncFolder)=runCatching {
        DocumentsContract.getTreeDocumentId(Uri.parse(folder.uri)).substringAfter(':').ifBlank{"所选目录"}
    }.getOrDefault("录音目录")
    fun picker(kind:String):Intent {
        val initial=DocumentsContract.buildDocumentUri("com.android.externalstorage.documents",
            if(kind=="RECORDER")"primary:Sounds" else "primary:Sounds/CallRecord")
        return Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
            .putExtra(DocumentsContract.EXTRA_INITIAL_URI,initial)
    }
    fun connect(c:Context,config:SyncConfig,uri:Uri,kind:String):SyncConfig = OperationGate.shared {
        require(uri.scheme=="content" && DocumentsContract.isTreeUri(uri) && (kind=="MIXED" || kind in callSources))
        val old=config.folders.find { it.uri==uri.toString() }
        val candidate=SyncFolder(old?.id?:UUID.randomUUID().toString(),uri.toString(),kind,
            old?.addedAt ?: if(config.enabled)System.currentTimeMillis() else 0L)
        require(!label(candidate).substringAfterLast('/').startsWith("."))
        require(!(kind=="RECORDER" && label(candidate).substringAfterLast('/').equals("CallRecord",true)))
        val resolver=c.contentResolver
        val existed=PhoneSync.granted(c,candidate)
        resolver.takePersistableUriPermission(uri,Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            check(PhoneSync.granted(c,candidate))
            val children=DocumentsContract.buildChildDocumentsUriUsingTree(uri,DocumentsContract.getTreeDocumentId(uri))
            checkNotNull(resolver.query(children,arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID),null,null,null))
                .use{ it.moveToFirst() }
            PhoneSync.save(c,config.copy(folders=config.folders.filterNot{it.id==candidate.id}+candidate))
        } catch(t:Throwable) {
            if(!existed)runCatching{resolver.releasePersistableUriPermission(uri,Intent.FLAG_GRANT_READ_URI_PERMISSION)}
            throw t
        }
    }
}
