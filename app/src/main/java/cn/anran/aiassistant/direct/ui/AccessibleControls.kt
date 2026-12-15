package cn.anran.aiassistant.direct.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

/** Preserve each action and its touch target when labels grow; never shrink text to fit a row. */
@OptIn(ExperimentalLayoutApi::class)
@Composable fun ActionRow(modifier:Modifier=Modifier,content:@Composable ()->Unit){
 FlowRow(modifier=modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp),verticalArrangement=Arrangement.spacedBy(8.dp)){content()}
}

/** Label and control share one accessibility/click target; authorization remains in the caller. */
@Composable fun SettingSwitch(label:String,checked:Boolean,enabled:Boolean=true,onCheckedChange:(Boolean)->Unit){
 SettingsToggle(label,"",checked,enabled,onCheckedChange)
}

@Composable fun CheckOption(label:String,checked:Boolean,enabled:Boolean=true,onCheckedChange:(Boolean)->Unit){
 Row(Modifier.fillMaxWidth().heightIn(min=48.dp).toggleable(checked,enabled=enabled,role=Role.Checkbox,onValueChange=onCheckedChange).padding(horizontal=4.dp,vertical=8.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)){
  Checkbox(checked=checked,onCheckedChange=null,enabled=enabled)
  Text(label,Modifier.weight(1f),style=MaterialTheme.typography.bodyMedium)
 }
}

@Composable fun RadioOption(label:String,selected:Boolean,enabled:Boolean=true,onClick:()->Unit){
 Row(Modifier.fillMaxWidth().heightIn(min=48.dp).selectable(selected,enabled=enabled,role=Role.RadioButton,onClick=onClick).padding(horizontal=4.dp,vertical=8.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)){
  RadioButton(selected=selected,onClick=null,enabled=enabled)
  Text(label,Modifier.weight(1f),style=MaterialTheme.typography.bodyMedium)
 }
}

@Composable fun DialogText(text:String){Text(text,Modifier.fillMaxWidth().heightIn(max=520.dp).verticalScroll(rememberScrollState()))}
@Composable fun FormBody(content:@Composable ColumnScope.()->Unit){Column(Modifier.fillMaxWidth().heightIn(max=520.dp).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp),content=content)}
