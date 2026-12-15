package cn.anran.aiassistant.direct.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import cn.anran.aiassistant.direct.maintenance.MaintenanceLedger
import cn.anran.aiassistant.direct.maintenance.OperationGate
import cn.anran.aiassistant.direct.strategy.ContextSelection
import cn.anran.aiassistant.direct.strategy.StrategyRepository
import org.json.JSONObject

@Composable
internal fun ReferenceSelection(scene:Boolean,generation:Long){
    val context = LocalContext.current
    val repository = StrategyRepository.get(context)
    val revision by repository.revisions.collectAsState()
    val profiles = remember(revision) { repository.profiles() }
    val selection = remember(revision) { repository.selection() }
    val main = selection.getString("mainScene")
    val secondary = StrategyRepository.strings(selection.optJSONArray("secondaryScenes"))
    val industries = StrategyRepository.strings(selection.optJSONArray("industries"))
    var error by remember { mutableStateOf("") }
    var extraScenes by remember { mutableStateOf(false) }

    fun update(transform: (ContextSelection) -> ContextSelection) {
        error = if (runCatching {
            OperationGate.shared {
                check(context.getSharedPreferences("settings", 0).getLong("generation", 0) == generation &&
                    !MaintenanceLedger.pending(context))
                repository.changeSelection(transform)
            }
        }.isSuccess) ""
            else "选择未保存，请重新选择"
    }
    val smart=selection.optBoolean(if(scene)"smartScene" else "smartIndustry")
    SettingsToggle("实时分析跟随话题","手动选择后按所选内容分析。重新开启会保留你的选项。",smart){enabled->
        update { if(scene)it.copy(smartScene=enabled) else it.copy(smartIndustry=enabled) }
    }
    if (scene) {
        val scenes = profiles.filter { it.getString("kind") == "SCENE" }
        for (profile in scenes) {
            val profileId = profile.getString("id")
            RadioOption(profile.getString("name"), selected = main == profileId) {
                update { it.copy(main = profileId, secondary = it.secondary - profileId, smartScene = false) }
            }
        }
        TextButton(onClick = { extraScenes = !extraScenes }) { Text(if (extraScenes) "收起辅助场景" else "设置辅助场景") }
        if (extraScenes) for (profile in scenes.filter { it.getString("id") != main }) {
            val profileId = profile.getString("id")
            CheckOption(profile.getString("name"), profileId in secondary, enabled = profileId in secondary || secondary.size < 2) { checked ->
                update { it.copy(secondary = if (checked) (it.secondary + profileId).distinct() else it.secondary - profileId,
                    smartScene = false) }
            }
        }
    } else {
        val levels = remember(profiles) { industryLevels(profiles) }
        IndustryChoices(levels, industries.toSet()) { profileId, checked ->
            update { it.copy(industries = if (checked) (it.industries + profileId).distinct() else it.industries - profileId,
                smartIndustry = false) }
        }
    }
    if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
}

internal fun industryLevels(profiles: List<JSONObject>): Map<String?, List<JSONObject>> =
    profiles.filter { it.getString("kind") == "INDUSTRY" }.groupBy {
        it.optString("parentId").takeUnless { parent -> parent.isBlank() || parent == "null" }
    }

@Composable
internal fun IndustryChoices(
    levels: Map<String?, List<JSONObject>>, selected: Set<String>, parent: String? = null,
    onChoice: (String, Boolean) -> Unit,
) {
    for (profile in levels[parent].orEmpty()) {
        val id = profile.getString("id")
        val name = profile.getString("name")
        key(id) {
            if (levels[id].isNullOrEmpty()) {
                CheckOption(name, id in selected) { onChoice(id, it) }
            } else {
                var open by remember { mutableStateOf(false) }
                DropdownMenuItem(
                    text = { Text(if (id in selected) "$name · 已选" else name) },
                    trailingIcon = { Icon(if (open) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null) },
                    onClick = { open = !open },
                )
                if (open) Column(Modifier.padding(start = 10.dp)) {
                    CheckOption("$name（通用）", id in selected) { onChoice(id, it) }
                    IndustryChoices(levels, selected, id, onChoice)
                }
            }
        }
    }
}
