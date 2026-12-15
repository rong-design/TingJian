package cn.anran.aiassistant.direct.sheets

import java.io.*
import java.net.*
import javax.net.ssl.SSLException
import java.security.GeneralSecurityException

internal fun certificateFailure(error:Throwable)=generateSequence(error){it.cause}.take(12).any {
    it is java.security.cert.CertificateException || it is java.security.cert.CertPathValidatorException ||
        it is javax.net.ssl.SSLPeerUnverifiedException
}

internal fun transientSheetsTls(error:IOException) =
    error is SSLException && !certificateFailure(error)

/** Never display provider payloads, file paths, addresses or credential exceptions. */
internal fun sheetsFailureMessage(e: Exception): String? = when (e) {
    is SheetsProblem -> when {
        e.quota || e.status == 429 -> "Google 请求额度暂时用尽"
        e.authorization && e.status in 400..403 -> "Google 登录未通过，请检查设备时间和表格连接"
        e.status == 401 -> "Google 登录已失效，请检查表格连接"
        e.status == 403 -> "Google 未允许访问这份表格，请核对共享权限"
        e.status == 404 -> "未找到目标表格，请核对链接和共享权限"
        e.status == 400 -> "Google 未接受表格请求，请核对工作表和表头"
        e.status in 500..599 -> "Google 服务暂时不可用"
        else -> "Google 未能完成请求"
    }
    is UnknownHostException -> "无法解析 Google 服务地址，请检查网络或代理"
    is SocketTimeoutException -> "连接 Google 服务超时"
    is SSLException -> if (certificateFailure(e)) "Google 证书验证失败，请核对系统时间和网络证书"
        else "与 Google 的安全连接中断，请检查网络"
    is ConnectException, is NoRouteToHostException -> "无法连接 Google 服务，请检查网络或代理"
    is SocketException, is EOFException -> "与 Google 服务的连接中断"
    is FileNotFoundException -> "无法打开本地同步文件，请检查存储空间"
    is GeneralSecurityException -> "无法读取或使用 Google 授权，请检查表格连接"
    is org.json.JSONException -> "同步数据格式异常，请核对表格与表格连接"
    else -> when (e.message) {
        "SHEETS_YIELD" -> "已保存上传进度"
        "SHEETS_ACCESS_CHANGED" -> "同步授权已变更"
        "SHEETS_SOURCE_CHANGED" -> "会话内容已变化，将按最新版本重试"
        "SHEETS_HEADERS_CONFLICT" -> "收件箱表头已变化，请核对工作表"
        "SHEETS_PARTS_CHANGED", "SHEETS_MARKER_WITHOUT_DATA", "SHEETS_READBACK_CONFLICT" -> "表格内容与上传记录不一致，已暂停写入"
        "SHEETS_BATCH_TOO_LARGE" -> "单次上传内容过大"
        "SHEETS_ROW_LIMIT" -> "收件箱行数已超过核对上限"
        "SHEETS_LOCAL_RECEIPT" -> "无法读写本地上传记录，请检查存储空间"
        else -> if (e is IOException) "Google 数据传输未完成" else null
    }
}
