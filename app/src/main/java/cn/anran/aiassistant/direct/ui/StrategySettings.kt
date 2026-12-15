package cn.anran.aiassistant.direct.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import cn.anran.aiassistant.direct.strategy.*
import cn.anran.aiassistant.direct.cloud.readBytesBounded
import cn.anran.aiassistant.direct.maintenance.OperationGate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.UUID

private enum class StrategyTool { BACKGROUND, MATCH, RECOGNITION, IMPORT, ROLLBACK }

@Composable
private fun IndustryManagementEntries(
    levels: Map<String?, List<JSONObject>>, parent: String? = null, onEdit: (JSONObject) -> Unit,
) {
    for (profile in levels[parent].orEmpty()) {
        val id = profile.getString("id")
        val name = profile.getString("name")
        val children = levels[id].orEmpty()
        key(id) {

            if (children.isEmpty()) {
                SettingsEntry(name, profile.getString("goal")) { onEdit(profile) }
            } else {
                var expanded by remember { mutableStateOf(false) }
                SettingsEntry(name, if (expanded) "收起分类" else "展开 ${children.size} 个分类") { expanded = !expanded }
                if (expanded) Column(Modifier.padding(start = 12.dp)) {
                    SettingsEntry("$name（通用）", profile.getString("goal")) { onEdit(profile) }
                    IndustryManagementEntries(levels, id, onEdit)
                }
            }
        }
    }
}

@Composable
fun StrategyManagement(kind: String) {
    val context = LocalContext.current
    val repository = remember(context) { StrategyRepository.get(context) }
    val revision by repository.revisions.collectAsState()
    val recovery by repository.recoveryNotice.collectAsState()
    val profiles = remember(revision) { repository.profiles() }
    val profilesById = remember(profiles) { profiles.associateBy { it.getString("id") } }
    val rules = remember(revision) { repository.rules() }
    val selection = remember(revision) { repository.selection() }
    val scope = rememberCoroutineScope()
    val prefs = remember(context) { context.getSharedPreferences("settings", 0) }
    var message by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var profileDraft by remember { mutableStateOf<JSONObject?>(null) }
    var profileArea by remember { mutableStateOf(ProfileEditArea.ALL) }
    var scopedRulesFor by remember { mutableStateOf<String?>(null) }
    var ruleDraft by remember { mutableStateOf<StrategyRule?>(null) }
    var ruleArea by remember { mutableStateOf(RuleEditArea.ALL) }
    var focusedRuleId by rememberSaveable { mutableStateOf<String?>(null) }
    var editRevision by remember { mutableLongStateOf(revision) }
    var inspectedRuleId by remember { mutableStateOf<String?>(null) }
    var inspectedRevision by remember { mutableLongStateOf(revision) }
    var removeRule by remember { mutableStateOf<StrategyRule?>(null) }
    var tool by remember { mutableStateOf<StrategyTool?>(null) }
    var busy by remember { mutableStateOf(false) }
    var importGeneration by rememberSaveable { mutableStateOf<Long?>(null) }
    var importRevision by rememberSaveable { mutableStateOf<Long?>(null) }
    fun report(text: String) { message = text }
    fun editProfile(profile: JSONObject, area: ProfileEditArea = ProfileEditArea.ALL) {
        error = ""
        editRevision = revision
        profileArea = area
        profileDraft = JSONObject(profile.toString())
    }
    fun editRule(rule: StrategyRule, area: RuleEditArea = RuleEditArea.ALL) {
        error = ""
        editRevision = revision
        ruleArea = area
        ruleDraft = rule
    }
    fun newRule(scopeId: String = "") {
        editRule(StrategyRule("user-" + UUID.randomUUID(), "", RuleLayer.USER, scopeId = scopeId, topic = "", message = ""))
    }
    fun inspectRule(rule: StrategyRule) {
        error = ""
        inspectedRevision = revision
        inspectedRuleId = rule.id
    }
    fun toggleRule(rule: StrategyRule, enabled: Boolean) {
        runCatching { repository.setRuleEnabled(rule, enabled) }
            .onSuccess { error = ""; report(if (enabled) "规则已启用。" else "规则已停用。") }
            .onFailure { error = "未保存，请重新核对规则。"; report(error) }
    }

    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) scope.launch {
            busy = true
            val saved = withContext(Dispatchers.IO) {
                runCatching {
                    val configuration = repository.exportConfiguration()
                    checkNotNull(context.contentResolver.openOutputStream(uri, "wt")).use { it.write(configuration.toByteArray()) }
                }.isSuccess
            }
            busy = false
            report(if (saved) "策略配置已导出，包含自填业务内容。" else "导出失败，请检查保存位置。")
        }
    }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        val generation = importGeneration
        val expectedRevision = importRevision
        importGeneration = null
        importRevision = null
        if (uri != null && generation != null && expectedRevision != null) scope.launch {
            busy = true
            val imported = withContext(Dispatchers.IO) {
                runCatching {
                    val bytes = checkNotNull(context.contentResolver.openInputStream(uri)).use { it.readBytesBounded(512 * 1024) }
                    OperationGate.shared {
                        check(prefs.getLong("generation", 0) == generation)
                        repository.importConfiguration(bytes.toString(Charsets.UTF_8), expectedRevision)
                    }
                }
            }
            busy = false
            report(when {
                imported.isSuccess -> "已导入，原设置可在高级设置中还原。"
                imported.exceptionOrNull()?.message == "STRATEGY_REVISION_CHANGED" -> "选择文件后配置发生变化，已保留更改。请重新确认导入。"
                else -> "导入未完成，请核对文件和当前数据空间。"
            })
        }
    }
    if (recovery.isNotBlank()) Text(recovery, color = MaterialTheme.colorScheme.error)
    if (message.isNotBlank()) Text(message, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodySmall)
    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())

    val nav=LocalSettingsNav.current
    val generation=remember(prefs){prefs.getLong("generation",0)}
    val sources=remember(revision){repository.ruleSources()}
    val sourceWrites=rememberProjectWrites(generation)
    fun saveSources(next:RuleSources){
        sourceWrites.save({OperationGate.shared{
            check(generation==prefs.getLong("generation",0))
            repository.setRuleSources(next,revision)
        }}){}
    }
    val custom=rules.filter{it.layer==RuleLayer.USER}
    val pending=custom.filter{it.approval==Approval.PENDING}
    val effective=remember(revision){
        val snapshot=repository.ruleSnapshot()
        RuleInheritance.resolve(snapshot.rules,snapshot.context)
    }
    val activeRules=remember(effective){effective.active.mapTo(hashSetOf()){it.id}}
    fun status(rule:StrategyRule):String=when {
        rule.approval==Approval.PENDING||rule.approval==Approval.REJECTED->ruleStatus(rule)
        rule.id in activeRules->"生效中"
        rule.id in effective.maskedIds->"已覆盖"
        !rule.enabled||(rule.layer==RuleLayer.USER&&!sources.personal)||(rule.layer==RuleLayer.SCENE&&!sources.scenes)->"已停用"
        else->"按场景启用"
    }
    var advanced by rememberSaveable(kind){mutableStateOf(false)}
    var inherited by rememberSaveable(kind){mutableStateOf(false)}
    if(sourceWrites.error)SettingNote("规则设置未保存，请核对后重试。")
    if(kind=="SUGGESTIONS"){
        SettingGroup("待你确认"){
            if(pending.isEmpty())SettingNote("还没有待确认的规则。")
            pending.forEach{rule->SettingRow(rule.name,"查看条件",JournalIcons["Bell"]){inspectRule(rule)}}
        }
        RuleSuggestions(generation,revision,repository,custom)
        SettingNote("规则建议需要你核对条件并批准后才会生效。")
    }else if(kind=="RULES"){
        SettingAction(JournalIcons["Plus"],"新建提醒规则"){newRule()}
        SettingHero("重要时再提醒","留意你在乎的事","对话中提醒",JournalIcons["BellRing"],warm=true,landscape=true)
        SettingsToggle("使用我的提醒规则","",sources.personal,JournalIcons["Bell"],enabled=!sourceWrites.busy){
            saveSources(sources.copy(personal=it))
        }
        SettingGroup("我的规则",action={
            TextButton(onClick={newRule()}){Text("新建");Icon(JournalIcons["ChevronRight"],null,Modifier.size(14.dp))}
        }){
            if(custom.isEmpty())SettingNote("还没有个人规则。可以先添加一句需要留意的话和想收到的提醒。")
            custom.forEach{rule->
                SettingRow(rule.name,status(rule),positive=rule.id in activeRules){focusedRuleId=rule.id;inspectRule(rule)}
            }
        }
        SettingGroup("规则与依据"){
            SettingRow("场景规则",icon=JournalIcons["Layers"]){nav.open("sceneM")}
            SettingRow("分析偏好",icon=JournalIcons["NotebookPen"]){nav.open("emphasisM")}
            SettingRow("规则建议",if(pending.isEmpty())"查看建议" else "${pending.size} 条待确认",JournalIcons["Lightbulb"]){nav.open("ruleSuggestionsM")}
            SettingRow("内置与继承规则",if(inherited)"收起" else "${rules.size-custom.size} 条",JournalIcons["BookOpen"]){inherited=!inherited}
            if(inherited)rules.filter{it.layer!=RuleLayer.USER}.forEach{rule->
                SettingRow(rule.name,status(rule),detail=profilesById[rule.scopeId]?.getString("name").orEmpty(),
                    positive=rule.id in activeRules){inspectRule(rule)}
            }
            SettingRow("高级设置",if(advanced)"收起" else "测试与配置",JournalIcons["SlidersHorizontal"]){advanced=!advanced}
        }
        if(advanced){
            val focused=custom.firstOrNull{it.id==focusedRuleId}?:custom.firstOrNull()
            if(focused!=null)SettingGroup(focused.name){
                val triggers=listOfNotNull(
                    focused.any.takeIf{it.isNotEmpty()}?.joinToString("、",prefix="包含任一项  "),
                    focused.all.takeIf{it.isNotEmpty()}?.joinToString("、",prefix="同时包含  ")
                ).joinToString(" · ")
                SettingRow("触发条件",detail=triggers){editRule(focused,RuleEditArea.CONDITIONS)}
                SettingRow("提醒内容",detail=focused.message){editRule(focused,RuleEditArea.MESSAGE)}
                if(focused.approval==Approval.APPROVED)SettingsToggle("启用此规则",
                    if(focused.overridesRuleId==null)"对后续对话生效。" else "停用后仍会屏蔽原来的规则。",
                    focused.enabled){toggleRule(focused,it)}
            }
            SettingsSection("应用预览") {
                SettingsEntry("试测提醒", "输入一句话，在本机核对命中、排除和冲突。") { tool = StrategyTool.MATCH }

                SettingsEntry("识别配置预览", "查看下次录音的候选词与来源。") { tool = StrategyTool.RECOGNITION }
            }
            SettingsSection("配置管理") {
                SettingsEntry("业务背景与优先热词", "用于已授权的文字分析。识别提示请在个人词库设置。") { error = ""; editRevision = revision; tool = StrategyTool.BACKGROUND }

                SettingsEntry("导出配置", "包含术语和规则。模型凭据不在此文件中。", onClick = if (busy) null else ({ exporter.launch("听见-策略配置.json") }))

                SettingsEntry("导入配置", "校验后替换当前的用户配置。", onClick = if (busy) null else ({ editRevision = revision; tool = StrategyTool.IMPORT }))

                SettingsEntry("还原上次配置", "恢复上一版用户配置并保留新的版本号。", onClick = if (busy) null else ({ editRevision = revision; tool = StrategyTool.ROLLBACK }))
            }
    
        }
    }else{
        val scene=kind=="SCENE"
        val label=if(scene)"场景" else "行业"
        val activeIds=if(scene)listOf(selection.getString("mainScene"))+StrategyRepository.strings(selection.optJSONArray("secondaryScenes"))
            else StrategyRepository.strings(selection.optJSONArray("industries"))
        val active=activeIds.mapNotNull(profilesById::get)
        var selecting by remember(kind){mutableStateOf(false)}
        if(scene)SettingGroup("规则来源"){
            SettingsToggle("使用场景默认规则","",sources.scenes,JournalIcons["Layers"],enabled=!sourceWrites.busy){
                saveSources(sources.copy(scenes=it))
            }
            SettingRow("我的提醒规则",icon=JournalIcons["BellRing"]){nav.open("rulesM")}
            SettingNote("个人规则优先。调整场景不会改动你已有的规则。")
        }
        SettingGroup(label){
            SettingRow("当前$label",active.joinToString("、"){it.getString("name")}.ifBlank{"通用"},
                JournalIcons[if(scene)"Layers" else "BriefcaseBusiness"]){selecting=true}
            if(!scene){
                IndustryGrant(generation)
                SettingNote("只从你选择的行业中挑选识别词，你可以随时关闭。")
            }
            SettingRow("高级设置",if(advanced)"收起" else if(scene)"目标与重点" else "术语与规则",
                JournalIcons["SlidersHorizontal"]){advanced=!advanced}
        }
        if(selecting)WorkbenchBottomPanel("选择$label",onClose={selecting=false}){
            ReferenceSelection(scene,generation)
        }
        if(advanced){
            active.forEachIndexed{index,profile->
                val description=if(scene)if(index==0)"主场景" else "次场景" else "已选行业"
                SettingRow(profile.getString("name"),description){editProfile(profile)}
            }
            active.firstOrNull()?.let { current ->
                val currentId = current.getString("id")
                val settingsTitle = if (active.size == 1) "配置内容" else current.getString("name") + "的配置"
                val terms = current.getJSONArray("terms")
                SettingsSection(settingsTitle) {
                    if (scene) {
                        SettingsEntry("目标", current.getString("goal")) { editProfile(current, ProfileEditArea.GOAL) }

                        val focus = StrategyRepository.strings(current.getJSONArray("focus")).joinToString("、")
                        SettingsEntry("侧重点", focus.ifBlank { "未填写" }) { editProfile(current, ProfileEditArea.FOCUS) }
                    } else {
                        val preview = (0 until minOf(terms.length(), 6)).joinToString("、") { terms.getJSONObject(it).getString("word") }
                        SettingsEntry("专业术语", preview.ifBlank { "未填写" }) { editProfile(current, ProfileEditArea.TERMS) }

                        val count = rules.count { it.scopeId == currentId }
                        SettingsEntry("行业规则", if (count == 0) "暂无专属规则" else "$count 条绑定到此行业的提醒规则") { scopedRulesFor = currentId }
                    }

                    SettingsEntry("分析策略", "实时分析、会后总结、待办和人物资料") { editProfile(current, ProfileEditArea.ANALYSIS) }
                }
            }
            SettingsSection(if (!scene || active.isEmpty()) "${label}配置" else "其他${label}配置") {
                SettingsEntry("新增自定义$label", icon = Icons.Outlined.Add) {
                    val base = profilesById.getValue(if (scene) "scene-general" else "industry-other")
                    editProfile(JSONObject(base.toString()).put("id", "${kind.lowercase()}-custom-${UUID.randomUUID()}").put("name", "新$label"))
                }
                if (scene) profiles.filter { it.getString("kind") == kind && it.getString("id") !in activeIds }.forEach { profile ->

                    SettingsEntry(profile.getString("name"), profile.getString("goal")) { editProfile(profile) }
                }
                else IndustryManagementEntries(remember(profiles) { industryLevels(profiles) }) { editProfile(it) }
            }
            SettingsSection("应用预览") {
                SettingsEntry("识别配置预览", "按下次录音的人员和项目预览候选词。") { tool = StrategyTool.RECOGNITION }
            }
        
        }
    }

    profileDraft?.let { profile ->
        val linkedRules = rules.filter { it.scopeId == profile.getString("id") }
        ProfileEditor(profile, profiles, profileArea, linkedRules.map { it.name }, error, onDismiss = { profileDraft = null }) {
            runCatching { repository.saveProfile(it, editRevision) }
                .onSuccess { profileDraft = null; report("配置内容已保存。") }
                .onFailure { error = strategyWriteError(it, "未保存，请核对名称、术语和行业层级。") }
        }
    }
    scopedRulesFor?.let { profile ->
        AlertDialog(onDismissRequest = { scopedRulesFor = null }, title = { Text("行业规则") }, text = { FormBody {
            SettingsSection(profilesById[profile]?.getString("name") ?: "所选行业") {
                val matched = rules.filter { it.scopeId == profile }
                if (matched.isEmpty()) SettingsEntry("暂无专属规则")
                matched.forEachIndexed { index, rule ->

                    SettingsEntry(rule.name, ruleStatus(rule)) { scopedRulesFor = null; inspectRule(rule) }
                }
            }
        } }, confirmButton = { TextButton(onClick = { scopedRulesFor = null; newRule(profile) }) { Text("新增行业规则") } },
            dismissButton = { TextButton(onClick = { scopedRulesFor = null }) { Text("关闭") } })
    }
    ruleDraft?.let { rule ->
        RuleEditor(rule, profiles, ruleArea, error, onDismiss = { ruleDraft = null }) { edited ->
            runCatching { repository.saveRule(edited, editRevision) }
                .onSuccess { ruleDraft = null; focusedRuleId = edited.id; report("提醒规则已保存。") }
                .onFailure { error = strategyWriteError(it, "未保存，请核对名称、触发条件与覆盖关系。") }
        }
    }
    rules.firstOrNull { it.id == inspectedRuleId }?.let { rule ->
        RuleDetails(
            rule, profilesById[rule.scopeId]?.getString("name"), error,
            dismiss = { inspectedRuleId = null; error = "" },
            edit = {
                inspectedRuleId = null
                editRule(if (rule.layer == RuleLayer.USER) rule else
                    rule.copy(id = "user-" + UUID.randomUUID(), layer = RuleLayer.USER, overridesRuleId = rule.id, approval = Approval.APPROVED))
            },
            approve = {
                runCatching { repository.saveRule(rule.copy(approval = Approval.APPROVED, version = rule.version + 1), inspectedRevision) }
                    .onSuccess { inspectedRuleId = null; report(if (rule.enabled) "已批准，规则从后续对话生效。" else "已批准，规则仍为停用。") }
                    .onFailure { error = strategyWriteError(it, "批准失败，请重新核对当前规则。") }
            },
            toggle = { enabled -> toggleRule(rule, enabled) },
            remove = { inspectedRuleId = null; editRevision = revision; removeRule = rule },
        )
    }
    removeRule?.let { rule ->
        AlertDialog(onDismissRequest = { removeRule = null }, title = { Text("移除「${rule.name}」？") },
            text = { DialogText(if (rule.overridesRuleId == null) "移除这条用户规则。" else "移除用户覆盖后，系统会重新按当前场景和行业判断继承规则。") },
            confirmButton = { TextButton(onClick = {
                removeRule = null
                runCatching { repository.removeUserRule(rule.id, editRevision) }
                    .onSuccess { report("规则已移除。") }
                    .onFailure { report(strategyWriteError(it, "移除失败，当前配置已保留。")) }
            }) { Text("移除规则") } },
            dismissButton = { TextButton(onClick = { removeRule = null }) { Text("取消") } })
    }

    when (tool) {
        StrategyTool.BACKGROUND -> BackgroundEditor(repository, error, dismiss = { tool = null }) { background, terms ->
            runCatching { repository.saveBackground(background, terms, editRevision) }
                .onSuccess { report("业务背景与热词已保存。"); tool = null }
                .onFailure { error = strategyWriteError(it, "未保存，请核对背景长度和词条数量。") }
        }
        StrategyTool.MATCH -> RuleMatchPreview(repository, revision) { tool = null }
        StrategyTool.RECOGNITION -> RecognitionPreview(revision) { tool = null }
        StrategyTool.IMPORT, StrategyTool.ROLLBACK -> {
            val importing = tool == StrategyTool.IMPORT
            val action = if (importing) "导入配置" else "还原上次配置"
            AlertDialog(onDismissRequest = { tool = null }, title = { Text(action) },
                text = { DialogText("此操作会替换本机的场景、行业、提醒规则及热词。") },
                confirmButton = { TextButton(onClick = {
                    tool = null
                    if (importing) {
                        importGeneration = prefs.getLong("generation", 0)
                        importRevision = editRevision
                        importer.launch("*/*")
                    } else runCatching { repository.rollback(editRevision) }
                        .onSuccess { report("已还原上次配置。") }
                        .onFailure { report(strategyWriteError(it, "暂时无法还原，当前配置已保留。")) }
                }) { Text(if (importing) "选择文件" else "确认还原") } },
                dismissButton = { TextButton(onClick = { tool = null }) { Text("取消") } })
        }
        null -> Unit
    }
}

private fun strategyWriteError(error: Throwable, fallback: String): String =
    if (error.message == "STRATEGY_REVISION_CHANGED") "配置已变化，已保留当前版本。请重新打开并核对后再操作。" else fallback

private fun ruleStatus(rule: StrategyRule): String = when (rule.approval) {
    Approval.PENDING -> "等待审核"
    Approval.REJECTED -> "审核未通过"
    Approval.BUILTIN_REFERENCE -> "内置参考"
    Approval.APPROVED -> if (rule.enabled) "已启用" else "已停用"
}

@Composable
private fun RuleDetails(
    rule: StrategyRule, scope: String?, error: String, dismiss: () -> Unit, edit: () -> Unit,
    approve: () -> Unit, toggle: (Boolean) -> Unit, remove: () -> Unit,
) {
    AlertDialog(onDismissRequest = dismiss, title = { Text(rule.name) }, text = { FormBody {
        val level = when (rule.level) {
            ReminderLevel.NORMAL -> "普通"
            ReminderLevel.IMPORTANT -> "重要"
            ReminderLevel.URGENT -> "紧急"
        }
        Text(listOf(ruleStatus(rule), scope ?: "全部场景与行业", level, "优先级 ${rule.priority}").joinToString(" · "),
            style = MaterialTheme.typography.bodySmall)
        SettingsSection("触发条件") {
            if (rule.any.isNotEmpty()) SettingsEntry("命中任一词", rule.any.joinToString("、"), summaryLines = Int.MAX_VALUE)
            if (rule.all.isNotEmpty()) SettingsEntry("同时包含", rule.all.joinToString("、"), summaryLines = Int.MAX_VALUE)
            if (rule.exclude.isNotEmpty()) SettingsEntry("排除", rule.exclude.joinToString("、"), summaryLines = Int.MAX_VALUE)
            if (rule.eventKeys.isNotEmpty()) SettingsEntry("独立事件区分词", rule.eventKeys.joinToString("、"), summaryLines = Int.MAX_VALUE)
        }
        Text(if (rule.effect == RuleEffect.SUPPRESS) "命中即抑制「${rule.topic}」" else rule.message)
        val channel = when (rule.channel) {
            ReminderChannel.TEXT -> "文字"
            ReminderChannel.HAPTIC -> "文字与振动"
            ReminderChannel.PRIVATE_AUDIO -> "私密语音"
        }
        Text("$channel · 冷却 ${rule.cooldownMs / 1000} 秒 · 有效 ${rule.ttlMs / 1000} 秒", style = MaterialTheme.typography.bodySmall)
        if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
        if (rule.layer == RuleLayer.USER && rule.approval == Approval.APPROVED) {
            SettingsToggle("启用此规则", if (rule.overridesRuleId == null) "保存后对后续对话生效。"
                else "停用后仍覆盖继承来源。", rule.enabled, onChange = toggle)
        }
        ActionRow {
            if (rule.layer == RuleLayer.USER && rule.approval == Approval.PENDING)
                TextButton(onClick = approve) { Text("确认条件并批准") }
            if (rule.layer == RuleLayer.USER) TextButton(onClick = remove) { Text("移除规则") }
        }
    } }, confirmButton = { TextButton(onClick = edit) { Text(if (rule.layer == RuleLayer.USER) "编辑" else "创建用户覆盖") } },
        dismissButton = { TextButton(onClick = dismiss) { Text("关闭") } })
}

@Composable
private fun BackgroundEditor(repository: StrategyRepository, error: String, dismiss: () -> Unit, save: (String, List<String>) -> Unit) {
    val configuration = remember(repository) { JSONObject(repository.json()) }
    var background by remember { mutableStateOf(configuration.optString("background")) }
    var terms by remember { mutableStateOf(StrategyRepository.strings(configuration.optJSONArray("userTerms")).joinToString("\n")) }
    AlertDialog(onDismissRequest = dismiss, title = { Text("业务背景与优先热词") }, text = { FormBody {
        Text("背景和旧词表用于既有分析配置。语音识别用词请在个人词库中单独设置。")
        OutlinedTextField(background, { background = it }, Modifier.fillMaxWidth(), label = { Text("业务背景") })
        OutlinedTextField(terms, { terms = it }, Modifier.fillMaxWidth(), label = { Text("热词，每行一个") })
        if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
    } }, confirmButton = { TextButton(onClick = { save(background, strategyLines(terms)) }) { Text("保存") } },
        dismissButton = { TextButton(onClick = dismiss) { Text("取消") } })
}

@Composable
private fun RuleMatchPreview(repository: StrategyRepository, revision: Long, dismiss: () -> Unit) {
    var input by remember { mutableStateOf("") }
    var result by remember(revision, input) { mutableStateOf("") }
    AlertDialog(onDismissRequest = dismiss, title = { Text("试测提醒") }, text = { FormBody {
        OutlinedTextField(input, { input = it }, Modifier.fillMaxWidth(), label = { Text("要测试的一句话") })
        if (result.isNotBlank()) Text(result, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    } }, confirmButton = { TextButton(enabled = input.isNotBlank(), onClick = {
        result = runCatching {
            val current = repository.ruleSnapshot()
            val matched = LocalRuleEngine.evaluate(current.rules, current.context, SourceText("preview", input, 1, true))
            val inherited = RuleInheritance.resolve(current.rules, current.context)
            (matched.reminders.map { "提醒：${it.rule.message}\n依据：${it.evidence}" } +
                matched.suppressed.map { "已抑制：${it.rule.topic}" } +
                matched.conflicts.map { "冲突未执行：${it.topic}" } +
                matched.shadowed.map { "被更高层覆盖：${it.rule.name}" } +
                inherited.maskedIds.map { "被用户覆盖或停用：$it" } +
                matched.excludedByCondition.map { "未满足条件或已排除：$it" })
                .joinToString("\n").ifBlank { "当前内容没有命中规则。" }
        }.getOrElse { "无法预览，请核对试测文本和规则配置。" }
    }) { Text("试测") } }, dismissButton = { TextButton(onClick = dismiss) { Text("关闭") } })
}

@Composable
internal fun RecognitionPreview(revision: Long, dismiss: () -> Unit) {
    val app=LocalContext.current.applicationContext
    val generation=VocabularySources.generation(app)
    val pending by VocabularySources.pending.collectAsState()
    var state by remember(revision,generation,pending){mutableStateOf<Result<List<VocabularySnapshot>>?>(null)}
    LaunchedEffect(revision,generation,pending){
        state=withContext(Dispatchers.IO) { runCatching {
            val selected=cn.anran.aiassistant.direct.identity.SessionParticipants
            val ids=selected.selected(app,selected.extras(app,null))
            val projects=pending.second.takeIf { pending.first==generation }.orEmpty()
            AsrTarget.entries.map { VocabularySources.freeze(app,"preview",it,ids,projects) }
        }}
    }
    AlertDialog(onDismissRequest=dismiss,title={ Text("识别配置预览") },text={FormBody{
        Text("按下次录音的人员和项目估算。导入以每份文件的设置为准，实际提交请看会话诊断。")
        if(state==null)Text("正在读取词库…")
        if(state?.isFailure==true)Text("暂时无法读取词库")
        for(result in state?.getOrNull().orEmpty()){
            Text(if(result.owner.target==AsrTarget.FILE)"文件转写" else "实时转写",style=MaterialTheme.typography.titleSmall)
            if(!result.owner.enabled)Text("辅助语音识别已关闭")
            else if(result.words.isEmpty())Text("暂无候选词")
            for((origin,items) in result.words.groupBy{it.origin}){
                val label=when(origin){
                    WordOrigin.PARTICIPANT->"识别人员"
                    WordOrigin.LIBRARY->"离线资料"
                    WordOrigin.PROJECT->"项目"
                    WordOrigin.INDUSTRY->"行业"
                    WordOrigin.PERSONAL->"常用词"
                    WordOrigin.SESSION->"本场"
                }
                Text(label+" · "+items.joinToString("、"){it.text})
            }
        }
    }},confirmButton={TextButton(onClick=dismiss){Text("关闭")}})
}
