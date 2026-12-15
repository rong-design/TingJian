package cn.anran.aiassistant.direct.ui

import androidx.compose.runtime.staticCompositionLocalOf

internal val SettingsTitles = linkedMapOf(
    "me" to "我的",
    "sourceM" to "来源与时长",
    "blockM" to "不同步的联系人",
    "guardM" to "录音守护",
    "spaceM" to "存储空间",
    "syncM" to "通话录音与同步",
    "backupM" to "隐私与备份",
    "recordM" to "录音设置",
    "finishM" to "会后整理",
    "wordM" to "个人词库",
    "rulesM" to "提醒规则",
    "birthM" to "生日提醒",
    "taskcalM" to "任务日历",
    "lookM" to "外观与动效",
    "sheetsM" to "Google Sheets",
    "modelM" to "AI 服务",
    "costM" to "诊断与费用",
    "locM" to "位置记录",
    "recallM" to "回顾偏好",
    "libsM" to "离线资料库",
    "logsM" to "同步记录",
    "olderM" to "同步历史录音",
    "jobsM" to "上传记录",
    "mainSearchM" to "查找设置",
    "folderM" to "录音目录",
    "vocabM" to "常用词",
    "alertM" to "见面留言",
    "speechM" to "语音服务",
    "textM" to "文字分析",
    "advM" to "高级配置",
    "privacyM" to "资料使用范围",
    "clearM" to "清除与重置",
    "testM" to "会话诊断",
    "costDetailM" to "用量明细",
    "filterWordsM" to "词汇来源",
    "voiceM" to "声纹识别",
    "checkM" to "导入前核对",
    "mapsM" to "常用地点",
    "backupListM" to "备份记录",
    "emphasisM" to "分析偏好",
    "industryM" to "行业参考词",
    "sceneM" to "场景规则",
    "birthdayListM" to "近期生日",
    "librarySearchM" to "查找资料",
    "restoreM" to "从备份恢复",
    "recoveryM" to "原音恢复",
    "technicalM" to "技术诊断",
    "ruleSuggestionsM" to "规则建议"
)
private val settingsAliases = mapOf(
    "words" to "wordM",
    "devices" to "recordM",
    "birthdays" to "birthM",
    "taskCalendar" to "taskcalM",
    "scene" to "sceneM",
    "industry" to "industryM",
    "rules" to "rulesM",
    "cloud" to "modelM",
    "backup" to "backupM",
    "diagnostics" to "costM",
    "sheets" to "sheetsM",
    "phoneSync" to "syncM",
    "storage" to "spaceM",
    "recordingGuard" to "guardM",
    "postMeeting" to "finishM"
)
private val iconNames = mapOf(
    "guardM" to "ShieldCheck",
    "spaceM" to "HardDrive",
    "syncM" to "Phone",
    "backupM" to "LockKeyhole",
    "recordM" to "Mic",
    "finishM" to "NotebookPen",
    "wordM" to "BookOpen",
    "rulesM" to "BellRing",
    "birthM" to "Cake",
    "taskcalM" to "CalendarDays",
    "lookM" to "Sun",
    "sheetsM" to "Table2",
    "modelM" to "Cloud",
    "costM" to "Activity",
    "locM" to "MapPin",
    "recallM" to "SlidersHorizontal",
    "libsM" to "Library",
    "vocabM" to "BookText",
    "logsM" to "History",
    "jobsM" to "UploadCloud",
    "testM" to "Stethoscope",
    "clearM" to "Trash2",
    "folderM" to "Folder",
    "alertM" to "Bookmark",
    "privacyM" to "Fingerprint",
    "sourceM" to "ListFilter",
    "mainSearchM" to "Search",
    "olderM" to "History",
    "blockM" to "UserRoundMinus",
    "textM" to "NotebookText",
    "speechM" to "AudioLines",
    "advM" to "SlidersHorizontal",
    "filterWordsM" to "ListFilter",
    "mapsM" to "Map",
    "voiceM" to "ScanFace",
    "backupListM" to "FolderLock",
    "birthdayListM" to "Cake",
    "costDetailM" to "ChartNoAxesColumn",
    "checkM" to "Check",
    "sceneM" to "Layers",
    "emphasisM" to "ScanText",
    "industryM" to "BriefcaseBusiness",
    "librarySearchM" to "Search",
    "restoreM" to "ArchiveRestore",
    "recoveryM" to "FileAudio",
    "technicalM" to "Stethoscope",
    "ruleSuggestionsM" to "Bell"
)
internal fun settingsIcon(route: String) = JournalIcons[iconNames[route] ?: "Settings2"]
internal fun canonicalSetting(route: String) = settingsAliases[route] ?: route

internal val SyncRoutes = setOf("sourceM","blockM","syncM","birthM","taskcalM","sheetsM","libsM","logsM",
    "olderM","jobsM","folderM","checkM","birthdayListM","librarySearchM")
internal val RecordingRoutes = setOf("recordM","finishM","wordM","rulesM","locM","vocabM","filterWordsM","mapsM",
    "emphasisM","industryM","sceneM","ruleSuggestionsM")
internal val PersonalRoutes = setOf("me","mainSearchM","lookM","recallM","alertM")
internal val PrivateRoutes = setOf("guardM","spaceM","backupM","modelM","costM","speechM","textM","advM",
    "privacyM","clearM","testM","costDetailM","voiceM","backupListM","restoreM","recoveryM","technicalM")

// 恢复系统保存的返回栈时，只保留当前版本仍可到达的前缀。
internal fun validSettingsPath(saved: List<String>) = saved.takeWhile { it in SettingsTitles }

internal fun nextSettingsPath(path: List<String>, next: String): List<String> {
    val route = canonicalSetting(next)
    if (route == "me") return emptyList()
    if (route !in SettingsTitles) return path
    if (route == "logsM" && path.lastOrNull()=="checkM") {
        // The successful hand-off has consumed the preview. Back cannot enter a stale confirmation.
        return nextSettingsPath(path.dropLastWhile { it == "olderM" || it == "checkM" }, route)
    }
    val prior = path.indexOf(route)
    return if (prior < 0) path + route else path.take(prior + 1)
}

internal class SettingsNav(
    val route: String,
    private val push: (String) -> Unit,
    private val pop: () -> Unit,
    private val directory: (String?) -> Unit
) {
    fun open(route: String) = push(route)
    fun back() = pop()
    fun person(id: String) = directory(id)
    fun people() = directory(null)
}

internal val LocalSettingsNav = staticCompositionLocalOf { SettingsNav("me", {}, {}, {}) }
