package com.team.smartwatch

import android.Manifest
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp

@Composable
internal fun EmergencyContactScreen(
    model: FallSosViewModel,
    onBack: () -> Unit,
    modifier: Modifier,
    demonstration: Boolean = true,
) {
    val context = LocalContext.current
    var enableOnSave by rememberSaveable { mutableStateOf(model.liveAutoSmsEnabled) }
    var permissionMessage by rememberSaveable { mutableStateOf<String?>(null) }
    var smsAllowed by rememberSaveable { mutableStateOf(hasSosSmsPermission(context)) }
    val draftChanged = model.hasContactChanges(demonstration, autoSms = !demonstration && enableOnSave)
    val requestSms = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        smsAllowed = allowed
        if (allowed) {
            model.saveContact(demonstration = false, autoSms = true)
        } else {
            if (!model.liveAutoSmsEnabled) {
                enableOnSave = false
                model.saveContact(demonstration = false)
            }
            permissionMessage = "短信权限未允许。可在系统设置里授权，或在手表 SOS 页面手动发送。"
        }
    }
    BackHandler(onBack = onBack)
    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        OutlinedButton(onClick = onBack) { Text(if (demonstration) "返回 SOS" else "返回首页") }
        Text("紧急联系人", style = MaterialTheme.typography.headlineMedium)
        Text(when {
            draftChanged -> "有未保存的更改"
            model.contacts.isNotEmpty() -> "已保存，可直接返回"
            else -> "还没有保存紧急联系人"
        })
        Text("最多 ${SOS_CONTACT_LIMIT} 位，联系人保存在本机。")
        model.draftContacts.forEachIndexed { index, contact ->
            Text("第 ${index + 1} 位", style = MaterialTheme.typography.titleMedium)
            OutlinedTextField(
                value = contact.name, onValueChange = { model.editContact(index, contact.copy(name = it)) },
                label = { Text("联系人称呼") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = contact.phone, onValueChange = { model.editContact(index, contact.copy(phone = it)) },
                label = { Text("手机号码") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { model.removeContact(index) }) { Text("移除第 ${index + 1} 位") }
            }
        }
        OutlinedButton(onClick = model::addContact, enabled = model.draftContacts.size < SOS_CONTACT_LIMIT) {
            Text("添加联系人")
        }
        OutlinedTextField(
            value = model.draftSmsPreset,
            onValueChange = { model.draftSmsPreset = it },
            label = { Text("SOS 短信正文") },
            supportingText = { Text("最多 $SOS_SMS_PRESET_LIMIT 字，留空用默认正文。手机位置会另附一行。") },
            isError = model.draftSmsPreset.trim().length > SOS_SMS_PRESET_LIMIT,
            minLines = 2,
            maxLines = 4,
            modifier = Modifier.fillMaxWidth(),
        )
        if (demonstration) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Switch(checked = model.draftEnabled, onCheckedChange = { model.draftEnabled = it })
                Text("自动群发短信（模拟）")
            }
            Text("手表确认求助后，模拟向全部已保存联系人发送一批短信。")
        } else if (!BuildConfig.D3_FAULT_INJECTION) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Switch(checked = enableOnSave, onCheckedChange = { enabled ->
                    enableOnSave = enabled
                    if (!enabled && model.liveAutoSmsEnabled) model.disableLiveSms()
                })
                Text("允许自动群发 SOS 短信")
            }
            Text("保存并授权后，手机先接收已确认的 SOS。打开「手表 SOS」页面时，自动向所有已保存联系人发送预设短信和位置。")
            Text(if (model.liveAutoSmsEnabled) "自动短信设置已开启" else "自动短信设置未开启")
            if (model.liveAutoSmsEnabled && !smsAllowed && !draftChanged) {
                OutlinedButton(onClick = {
                    permissionMessage = null
                    requestSms.launch(Manifest.permission.SEND_SMS)
                }) { Text("授权发送短信") }
            }
            SosLocationPermission(demonstration = false)
        }
        Button(enabled = draftChanged && model.draftSmsPreset.trim().length <= SOS_SMS_PRESET_LIMIT, onClick = {
            permissionMessage = null
            if (!demonstration && enableOnSave && !hasSosSmsPermission(context)) {
                requestSms.launch(Manifest.permission.SEND_SMS)
            } else model.saveContact(demonstration, autoSms = !demonstration && enableOnSave)
        }) { Text("保存联系人设置") }
        permissionMessage?.let { Text(it) }
        if (demonstration) OutlinedButton(onClick = model::fillDemoContact) { Text("填入 3 位演示联系人") }
        if (model.settingsMessage.isNotEmpty()) Text(model.settingsMessage)
    }
}
