package com.cctomato.tomatofile.ui.source

import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.cctomato.tomatofile.data.model.SourceType
import com.cctomato.tomatofile.ui.components.AppBackground
import com.cctomato.tomatofile.ui.components.GradientButton
import com.cctomato.tomatofile.ui.components.ScreenTopBar
import com.cctomato.tomatofile.ui.components.SourceBadge
import com.cctomato.tomatofile.ui.components.sourceIcon
import com.cctomato.tomatofile.ui.theme.TomatoAccents
import com.cctomato.tomatofile.ui.theme.TomatoGradients
import com.cctomato.tomatofile.ui.tv.LocalTvMode
import java.io.File

@Composable
fun AddSourceScreen(
    editId: String,
    onBack: () -> Unit,
    onSaved: () -> Unit,
    viewModel: AddSourceViewModel = viewModel()
) {
    val form by viewModel.form.collectAsStateWithLifecycle()
    val test by viewModel.testState.collectAsStateWithLifecycle()
    val saving by viewModel.saving.collectAsStateWithLifecycle()
    var passwordVisible by remember { mutableStateOf(false) }
    val appContext = androidx.compose.ui.platform.LocalContext.current
    val tv = LocalTvMode.current
    var bridge by remember { mutableStateOf<SourceBridgeServer?>(null) }
    var bridgeReceived by remember { mutableStateOf(false) }
    var bridgeError by remember { mutableStateOf<String?>(null) }

    // Directory picker for LOCAL sources: asking the user to type an absolute path is error prone,
    // so the system folder picker provides it instead. The tree URI is resolved to a real path when
    // possible; otherwise the picker result is shown as-is so the entry is still usable.
    val pickFolder = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val path = runCatching { volumePathOf(appContext, uri) }.getOrNull()
        if (path.isNullOrBlank()) {
            bridgeError = "无法解析该目录的路径，请换一个目录"
            return@rememberLauncherForActivityResult
        }
        // Keep read access across restarts for the chosen tree, which mirrors what the file
        // browser needs when it walks this folder later.
        runCatching {
            appContext.contentResolver.takePersistableUriPermission(
                uri,
                android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        }
        viewModel.update { current ->
            current.copy(
                localPath = path,
                name = current.name.ifBlank { path.substringAfterLast('/') }
            )
        }
    }

    fun closeBridge() {
        bridge?.stop()
        bridge = null
        bridgeReceived = false
        bridgeError = null
    }

    fun openBridge() {
        bridge?.stop()
        bridgeReceived = false
        bridgeError = null
        val server = SourceBridgeServer.start(appContext) { draft ->
            val type = runCatching { SourceType.valueOf(draft.type) }
                .getOrDefault(SourceType.WEBDAV)
            viewModel.update { current ->
                current.copy(
                    type = type,
                    name = draft.name,
                    localPath = draft.localPath,
                    url = draft.url,
                    host = draft.host,
                    port = draft.port,
                    share = draft.share,
                    rootPath = draft.rootPath,
                    domain = draft.domain,
                    username = draft.username,
                    password = draft.password,
                    secure = draft.secure
                )
            }
            bridgeReceived = true
        }
        if (server == null) {
            bridgeError = "无法启动手机填写服务，请检查网络后重试"
        } else {
            bridge = server
        }
    }

    DisposableEffect(Unit) {
        onDispose { bridge?.stop() }
    }

    val localRoot = remember {
        Environment.getExternalStorageDirectory()?.absolutePath ?: "/storage/emulated/0"
    }
    val privateDir = remember { appContext.filesDir.absolutePath }

    AppBackground {
        Scaffold(
            containerColor = Color.Transparent,
            contentWindowInsets = androidx.compose.foundation.layout.WindowInsets(0, 0, 0, 0)
        ) { padding ->
            Column(
                Modifier
                    .fillMaxSize()
                    // Keeps the focused field above the soft keyboard instead of letting it be
                    // covered, which matters for the long WebDAV / SMB forms.
                    .imePadding()
                    .padding(padding)
            ) {
                ScreenTopBar(
                    title = if (viewModel.isEditing) "编辑存储" else "添加存储",
                    subtitle = if (viewModel.isEditing) form.name else "把散落在各处的文件收进一个应用",
                    onBack = onBack
                )
                LazyColumn(
                    Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    item {
                        TypeSelector(
                            selected = form.type,
                            enabled = !viewModel.isEditing,
                            onSelected = { type ->
                                viewModel.update {
                                    it.copy(
                                        type = type,
                                        name = it.name.ifBlank { type.label + " 存储" }
                                    )
                                }
                            }
                        )
                    }
                    if (tv && !viewModel.isEditing) {
                        item {
                            OutlinedButton(
                                onClick = { openBridge() },
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Icon(
                                    Icons.Rounded.Link,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(Modifier.width(8.dp))
                                Text("手机扫码填写参数")
                            }
                        }
                    }
                    item {
                        FormField(
                            label = "名称",
                            value = form.name,
                            placeholder = "例如：家里的 NAS",
                            leadingIcon = Icons.Rounded.Storage,
                            onValueChange = { viewModel.update { f -> f.copy(name = it) } }
                        )
                    }

                    when (form.type) {
                        SourceType.LOCAL -> {
                            item {
                                // Picking the directory is the primary action; the text field stays
                                // for cases where a path is pasted or the picker cannot resolve one.
                                OutlinedButton(
                                    onClick = { pickFolder.launch(null) },
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Icon(
                                        Icons.Rounded.Folder,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text("选择目录")
                                }
                            }
                            item {
                                FormField(
                                    label = "本地目录",
                                    value = form.localPath,
                                    placeholder = "点击上面的按钮选择，或手动填写路径",
                                    leadingIcon = Icons.Rounded.Folder,
                                    onValueChange = { viewModel.update { f -> f.copy(localPath = it) } }
                                )
                            }
                            item {
                                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    val shortcuts = listOf(
                                        "内部存储" to localRoot,
                                        "下载" to "$localRoot/Download",
                                        "图片" to "$localRoot/Pictures",
                                        "相机" to "$localRoot/DCIM/Camera",
                                        "应用私有" to privateDir
                                    )
                                    items(shortcuts) { (label, path) ->
                                        ShortcutChip(label) {
                                            viewModel.update { f -> f.copy(localPath = path) }
                                        }
                                    }
                                }
                            }
                        }
                        SourceType.WEBDAV -> {
                            item {
                                FormField(
                                    label = "WebDAV 地址",
                                    value = form.url,
                                    placeholder = "https://example.com/remote.php/dav/files/me/",
                                    leadingIcon = Icons.Rounded.Link,
                                    keyboardType = KeyboardType.Uri,
                                    onValueChange = { viewModel.update { f -> f.copy(url = it) } }
                                )
                            }
                            item {
                                FormField(
                                    label = "用户名",
                                    value = form.username,
                                    placeholder = "可留空",
                                    leadingIcon = Icons.Rounded.Person,
                                    onValueChange = { viewModel.update { f -> f.copy(username = it) } }
                                )
                            }
                            item {
                                PasswordField(
                                    value = form.password,
                                    visible = passwordVisible,
                                    onVisibilityChange = { passwordVisible = it },
                                    onValueChange = { viewModel.update { f -> f.copy(password = it) } }
                                )
                            }
                            item {
                                HintCard("兼容 Nextcloud、Alist、群晖、坚果云等 WebDAV 服务，使用 Basic 认证。")
                            }
                        }
                        SourceType.SMB -> {
                            item {
                                FormField(
                                    label = "服务器地址",
                                    value = form.host,
                                    placeholder = "192.168.1.10 或 nas.local",
                                    leadingIcon = Icons.Rounded.Dns,
                                    keyboardType = KeyboardType.Uri,
                                    onValueChange = { viewModel.update { f -> f.copy(host = it) } }
                                )
                            }
                            item {
                                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    FormField(
                                        label = "端口",
                                        value = form.port,
                                        placeholder = "445",
                                        leadingIcon = Icons.Rounded.Language,
                                        keyboardType = KeyboardType.Number,
                                        modifier = Modifier.weight(0.8f),
                                        onValueChange = { viewModel.update { f -> f.copy(port = it) } }
                                    )
                                    FormField(
                                        label = "共享名",
                                        value = form.share,
                                        placeholder = "shared",
                                        leadingIcon = Icons.Rounded.Folder,
                                        modifier = Modifier.weight(1.2f),
                                        onValueChange = { viewModel.update { f -> f.copy(share = it) } }
                                    )
                                }
                            }
                            item {
                                FormField(
                                    label = "子目录",
                                    value = form.rootPath,
                                    placeholder = "/",
                                    leadingIcon = Icons.Rounded.Folder,
                                    onValueChange = { viewModel.update { f -> f.copy(rootPath = it) } }
                                )
                            }
                            item {
                                FormField(
                                    label = "域 / 工作组",
                                    value = form.domain,
                                    placeholder = "可留空",
                                    leadingIcon = Icons.Rounded.Dns,
                                    onValueChange = { viewModel.update { f -> f.copy(domain = it) } }
                                )
                            }
                            item {
                                FormField(
                                    label = "用户名",
                                    value = form.username,
                                    placeholder = "可留空（匿名）",
                                    leadingIcon = Icons.Rounded.Person,
                                    onValueChange = { viewModel.update { f -> f.copy(username = it) } }
                                )
                            }
                            item {
                                PasswordField(
                                    value = form.password,
                                    visible = passwordVisible,
                                    onVisibilityChange = { passwordVisible = it },
                                    onValueChange = { viewModel.update { f -> f.copy(password = it) } }
                                )
                            }
                            item { HintCard("支持 SMB 2.0 / 2.1 / 3.x，端口通常为 445。") }
                        }
                        SourceType.FTP -> {
                            item {
                                FormField(
                                    label = "服务器地址",
                                    value = form.host,
                                    placeholder = "ftp.example.com",
                                    leadingIcon = Icons.Rounded.Dns,
                                    keyboardType = KeyboardType.Uri,
                                    onValueChange = { viewModel.update { f -> f.copy(host = it) } }
                                )
                            }
                            item {
                                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    FormField(
                                        label = "端口",
                                        value = form.port,
                                        placeholder = "21",
                                        leadingIcon = Icons.Rounded.Language,
                                        keyboardType = KeyboardType.Number,
                                        modifier = Modifier.weight(0.8f),
                                        onValueChange = { viewModel.update { f -> f.copy(port = it) } }
                                    )
                                    FormField(
                                        label = "根目录",
                                        value = form.rootPath,
                                        placeholder = "/",
                                        leadingIcon = Icons.Rounded.Folder,
                                        modifier = Modifier.weight(1.2f),
                                        onValueChange = { viewModel.update { f -> f.copy(rootPath = it) } }
                                    )
                                }
                            }
                            item {
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(18.dp))
                                        .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
                                        .padding(horizontal = 16.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text("使用 FTPS（显式 TLS）", style = MaterialTheme.typography.titleMedium)
                                        Text(
                                            "适用于要求加密的 FTP 服务器",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    Switch(
                                        checked = form.secure,
                                        onCheckedChange = { enabled ->
                                            viewModel.update { f -> f.copy(secure = enabled) }
                                        }
                                    )
                                }
                            }
                            item {
                                FormField(
                                    label = "用户名",
                                    value = form.username,
                                    placeholder = "可留空（匿名）",
                                    leadingIcon = Icons.Rounded.Person,
                                    onValueChange = { viewModel.update { f -> f.copy(username = it) } }
                                )
                            }
                            item {
                                PasswordField(
                                    value = form.password,
                                    visible = passwordVisible,
                                    onVisibilityChange = { passwordVisible = it },
                                    onValueChange = { viewModel.update { f -> f.copy(password = it) } }
                                )
                            }
                            item { HintCard("使用被动模式（PASV）传输。") }
                        }
                    }

                    item {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            OutlinedButton(
                                onClick = { viewModel.testConnection() },
                                shape = RoundedCornerShape(16.dp),
                                enabled = !test.testing && !saving
                            ) {
                                if (test.testing) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(16.dp),
                                        strokeWidth = 2.dp,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text("正在连接…")
                                } else {
                                    Text("测试连接")
                                }
                            }
                        }
                    }
                    test.message?.let { message ->
                        item {
                            TestResultCard(message = message, success = test.success)
                        }
                    }
                    item {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .padding(top = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                Icons.Rounded.Lock,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(14.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                "密码经 Android Keystore 加密后仅保存在本机",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
                Box(
                    Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.background.copy(alpha = 0.94f))
                        .navigationBarsPadding()
                        .padding(horizontal = 20.dp, vertical = 10.dp)
                ) {
                    GradientButton(
                        text = if (saving) "正在保存…" else "保存存储",
                        onClick = {
                            viewModel.save { onSaved() }
                        },
                        modifier = Modifier.fillMaxWidth(),
                        icon = Icons.Rounded.CheckCircle,
                        enabled = !saving && !test.testing
                    )
                }
            }
        }
    }

    if (bridge != null || bridgeError != null) {
        AlertDialog(
            onDismissRequest = { closeBridge() },
            title = { Text("手机扫码填写") },
            text = {
                Column(
                    Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    val url = bridge?.pageUrl.orEmpty()
                    if (url.isNotBlank()) {
                        QrCode(content = url, size = 220)
                        Spacer(Modifier.height(12.dp))
                        Text(
                            url,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center
                        )
                        Spacer(Modifier.height(10.dp))
                        Text(
                            if (bridgeReceived) {
                                "已收到手机提交，参数已回显，请核对后保存"
                            } else {
                                "用手机相机扫码，在同一局域网内填写并提交"
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (bridgeReceived) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center
                        )
                    } else {
                        Text(bridgeError ?: "未获取到局域网 IP，请检查网络连接")
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { closeBridge() }) { Text("关闭") }
            }
        )
    }
}

@Composable
private fun TypeSelector(selected: SourceType, enabled: Boolean, onSelected: (SourceType) -> Unit) {
    LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        items(SourceType.entries) { type ->
            val active = type == selected
            val accent = TomatoAccents.forSource(type)
            Column(
                Modifier
                    .width(84.dp)
                    .clip(RoundedCornerShape(19.dp))
                    .background(
                        if (active) {
                            Brush.linearGradient(TomatoGradients.forSource(type))
                        } else {
                            Brush.linearGradient(
                                listOf(
                                    MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                                    MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f)
                                )
                            )
                        }
                    )
                    .clickable(enabled = enabled) { onSelected(type) }
                    .padding(vertical = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Icon(
                    sourceIcon(type),
                    contentDescription = type.label,
                    tint = if (active) Color.White else accent,
                    modifier = Modifier.size(25.dp)
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    type.label,
                    style = MaterialTheme.typography.labelLarge,
                    color = if (active) Color.White else MaterialTheme.colorScheme.onSurface
                )
            }
        }
    }
}

@Composable
private fun FormField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String = "",
    leadingIcon: ImageVector? = null,
    keyboardType: KeyboardType = KeyboardType.Text,
    modifier: Modifier = Modifier
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier.fillMaxWidth(),
        label = { Text(label) },
        placeholder = { Text(placeholder, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        leadingIcon = leadingIcon?.let {
            { Icon(it, contentDescription = null, tint = MaterialTheme.colorScheme.primary) }
        },
        singleLine = true,
        shape = RoundedCornerShape(18.dp),
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType)
    )
}

@Composable
private fun PasswordField(
    value: String,
    visible: Boolean,
    onVisibilityChange: (Boolean) -> Unit,
    onValueChange: (String) -> Unit
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = Modifier.fillMaxWidth(),
        label = { Text("密码") },
        leadingIcon = { Icon(Icons.Rounded.Key, contentDescription = null, tint = MaterialTheme.colorScheme.primary) },
        trailingIcon = {
            IconButton(onClick = { onVisibilityChange(!visible) }) {
                Icon(
                    if (visible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                    contentDescription = if (visible) "隐藏密码" else "显示密码"
                )
            }
        },
        singleLine = true,
        shape = RoundedCornerShape(18.dp),
        visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password)
    )
}

@Composable
private fun ShortcutChip(label: String, onClick: () -> Unit) {
    Text(
        label,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier
            .clip(RoundedCornerShape(11.dp))
            .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.6f))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp)
    )
}

@Composable
private fun HintCard(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f))
            .padding(horizontal = 14.dp, vertical = 10.dp)
    )
}

@Composable
private fun TestResultCard(message: String, success: Boolean) {
    val background = if (success) {
        MaterialTheme.colorScheme.secondaryContainer
    } else {
        MaterialTheme.colorScheme.errorContainer
    }
    val foreground = if (success) {
        MaterialTheme.colorScheme.onSecondaryContainer
    } else {
        MaterialTheme.colorScheme.onErrorContainer
    }
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(background)
            .padding(horizontal = 14.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            if (success) Icons.Rounded.CheckCircle else Icons.Rounded.ErrorOutline,
            contentDescription = null,
            tint = foreground,
            modifier = Modifier.size(20.dp)
        )
        Spacer(Modifier.width(8.dp))
        Text(message, style = MaterialTheme.typography.bodyMedium, color = foreground)
    }
}
/**
 * Converts a Storage Access Framework tree URI into a filesystem path.
 *
 * The system folder picker only hands back `content://` URIs; the file browser works with real
 * paths, so the common primary/sd card volumes are translated here. Anything else returns null and
 * the caller asks for a different folder.
 */
private fun volumePathOf(context: android.content.Context, uri: Uri): String? {
    val docId = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull() ?: return null
    val parts = docId.split(':', limit = 2)
    val volume = parts.getOrNull(0).orEmpty()
    val relative = parts.getOrNull(1).orEmpty()

    val base = when {
        volume.equals("primary", ignoreCase = true) ->
            Environment.getExternalStorageDirectory().absolutePath
        volume.startsWith("home", ignoreCase = true) -> null
        else -> "/storage/$volume"
    } ?: return null

    return if (relative.isBlank()) base else "$base/${relative.trim('/')}"
}
