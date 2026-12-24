package io.github.mhe1239.baton

import android.app.Activity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryScrollableTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

private fun titleFor(state: UiState, pickedProject: String?): String = when (state.screen) {
    Screen.Projects -> state.pc?.name.orEmpty()
    Screen.Worktrees -> {
        val note = state.pc?.name.orEmpty()
        val project = state.target?.project ?: pickedProject
        if (project.isNullOrBlank()) note else "$note / ${baseName(project)}"
    }
    Screen.Sessions -> {
        val t = state.target ?: return state.pc?.name.orEmpty()
        "${state.pc?.name ?: t.pc} / ${baseName(t.project)}"
    }
    Screen.Chat -> state.target?.title.orEmpty()
    Screen.Settings -> "설정"
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BatonApp(vm: BatonViewModel) {
    val state by vm.state.collectAsState()
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
        val activity = LocalContext.current as? Activity
        val goBack = { if (!vm.back()) activity?.finish() }
        var pickedProject by remember { mutableStateOf<String?>(null) }
        BackHandler { goBack() }
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            contentWindowInsets = WindowInsets.safeDrawing,
            topBar = {
                Column {
                    TopAppBar(
                        navigationIcon = {
                            if (state.screen != Screen.Projects) {
                                IconButton(
                                    onClick = goBack,
                                    modifier = Modifier.semantics { contentDescription = "뒤로" },
                                ) {
                                    Text("‹", style = MaterialTheme.typography.headlineMedium)
                                }
                            }
                        },
                        title = {
                            Text(
                                text = titleFor(state, pickedProject),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        actions = {
                            TextButton(
                                onClick = vm::refresh,
                                modifier = Modifier.heightIn(min = 48.dp),
                            ) { Text("새로고침") }
                            TextButton(
                                onClick = vm::openSettings,
                                modifier = Modifier.heightIn(min = 48.dp),
                            ) { Text("설정") }
                        },
                    )
                    // 제목 칸은 좁아 대상이 잘리므로 채팅에서는 아래 한 줄을 따로 쓴다
                    state.target?.takeIf { state.screen == Screen.Chat }?.let { t ->
                        Text(
                            text = "${t.pc} / ${baseName(t.project)} / ${t.agent.name}",
                            modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    state.message?.let { msg ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(MaterialTheme.colorScheme.surfaceVariant)
                                .padding(start = 16.dp, end = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = msg,
                                modifier = Modifier.weight(1f).padding(vertical = 8.dp),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            TextButton(
                                onClick = vm::clearMessage,
                                modifier = Modifier.heightIn(min = 48.dp),
                            ) { Text("닫기") }
                        }
                    }
                    if (state.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            },
        ) { padding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .consumeWindowInsets(padding),
            ) {
                when (state.screen) {
                    Screen.Projects -> ProjectsScreen(state, vm) { path ->
                        pickedProject = path
                        vm.selectProject(path)
                    }
                    Screen.Worktrees -> WorktreesScreen(state, vm)
                    Screen.Sessions -> SessionsScreen(state, vm)
                    Screen.Chat -> ChatScreen(state, vm)
                    Screen.Settings -> SettingsScreen(state, vm)
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ProjectsScreen(state: UiState, vm: BatonViewModel, onOpenProject: (String) -> Unit) {
    Column(Modifier.fillMaxSize()) {
        val pcs = state.saved.pcs
        if (pcs.isNotEmpty()) {
            val selected = pcs.indexOfFirst { it.name == state.pc?.name }.coerceAtLeast(0)
            PrimaryScrollableTabRow(selectedTabIndex = selected, edgePadding = 0.dp) {
                pcs.forEachIndexed { i, pc ->
                    Tab(
                        selected = i == selected,
                        onClick = { vm.selectPc(pc) },
                        text = { Text(pc.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    )
                }
            }
        }
        if (state.projects.isEmpty() && !state.loading) {
            Text(
                text = "프로젝트가 없습니다",
                modifier = Modifier.padding(16.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            LazyColumn(Modifier.fillMaxSize()) {
                items(state.projects) { path ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onOpenProject(path) }
                            .heightIn(min = 48.dp)
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                    ) {
                        Text(baseName(path), style = MaterialTheme.typography.bodyLarge)
                        Text(
                            text = path,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun WorktreesScreen(state: UiState, vm: BatonViewModel) {
    LazyColumn(Modifier.fillMaxSize()) {
        items(state.worktrees, key = { it.path }) { w ->
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { vm.selectWorktree(w) }
                    .heightIn(min = 48.dp)
                    .padding(horizontal = 16.dp, vertical = 10.dp),
            ) {
                Text(baseName(w.path), style = MaterialTheme.typography.bodyLarge)
                Text(
                    text = w.branch.ifBlank { "detached" },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SessionsScreen(state: UiState, vm: BatonViewModel) {
    Column(Modifier.fillMaxSize()) {
        val current = state.target?.agent ?: Agent.claude
        val agents = Agent.values()
        SingleChoiceSegmentedButtonRow(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
        ) {
            agents.forEachIndexed { i, agent ->
                SegmentedButton(
                    selected = current == agent,
                    onClick = { vm.setAgent(agent) },
                    shape = SegmentedButtonDefaults.itemShape(index = i, count = agents.size),
                ) { Text(agent.name) }
            }
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { vm.openSession(null) }
                .heightIn(min = 48.dp)
                .padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("+ 새 세션", style = MaterialTheme.typography.bodyLarge)
        }
        LazyColumn(Modifier.fillMaxSize()) {
            items(state.sessions, key = { it.id }) { session ->
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { vm.openSession(session) }
                        .heightIn(min = 48.dp)
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                ) {
                    Text(session.title, style = MaterialTheme.typography.bodyLarge)
                    Text(
                        text = session.mtime,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = session.preview,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }
    }
}

@Composable
private fun ChatScreen(state: UiState, vm: BatonViewModel) {
    val listState = rememberLazyListState()
    // StateFlow 값을 입력창에 바로 묶으면 한글 조합이 끊길 수 있어 화면 값을 따로 두고 vm에 함께 쓴다
    var draft by remember(state.target?.let(::chatKey)) { mutableStateOf(state.draft) }

    // 전송이 받아들여지면 vm이 비운다. 그 사이 새로 친 글자는 지우지 않게 최신 값을 본다
    LaunchedEffect(state.draft) {
        if (vm.state.value.draft.isEmpty()) draft = ""
    }

    LaunchedEffect(state.turns.size, state.turns.lastOrNull()?.assistant) {
        if (state.turns.isNotEmpty()) listState.animateScrollToItem(state.turns.size)
    }

    Column(Modifier.fillMaxSize()) {
        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            itemsIndexed(state.turns) { index, turn ->
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        Surface(
                            color = MaterialTheme.colorScheme.primaryContainer,
                            shape = RoundedCornerShape(12.dp),
                        ) {
                            Text(
                                text = turn.user,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                            )
                        }
                    }
                    if (turn.assistant.isNotEmpty()) {
                        var expanded by rememberSaveable(turn.user, turn.assistant) {
                            mutableStateOf(false)
                        }
                        val long = turn.assistant.length > 600
                        Column(Modifier.fillMaxWidth()) {
                            SelectionContainer {
                                Text(
                                    text = if (long && !expanded) turn.assistant.take(600) else turn.assistant,
                                )
                            }
                            if (long && !expanded) {
                                TextButton(
                                    onClick = { expanded = true },
                                    modifier = Modifier.heightIn(min = 48.dp),
                                ) { Text("더보기") }
                            }
                        }
                    }
                    if (state.running && index == state.turns.lastIndex) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                            )
                            Spacer(Modifier.width(8.dp))
                            Text("실행 중", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
            item { Spacer(Modifier.height(1.dp)) }
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .imePadding()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                value = draft,
                onValueChange = {
                    draft = it
                    vm.setDraft(it)
                },
                modifier = Modifier.weight(1f),
                maxLines = 6,
                placeholder = { Text("명령을 입력하세요") },
            )
            Button(
                onClick = { vm.send(draft.trim()) },
                enabled = draft.isNotBlank() && !state.running && !state.loading,
                modifier = Modifier.heightIn(min = 48.dp),
            ) { Text("전송") }
        }
    }
}

@Composable
private fun SettingsScreen(state: UiState, vm: BatonViewModel) {
    val pcs = state.saved.pcs
    var showForm by remember { mutableStateOf(false) }
    var editIndex by remember { mutableStateOf<Int?>(null) }
    var name by remember { mutableStateOf("") }
    var address by remember { mutableStateOf("") }
    // 토큰은 화면 회전 복원 대상에 남기지 않는다
    var token by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var deleteIndex by remember { mutableStateOf<Int?>(null) }
    var pkg by rememberSaveable(state.saved.returnPackage) { mutableStateOf(state.saved.returnPackage) }
    var action by rememberSaveable(state.saved.returnAction) { mutableStateOf(state.saved.returnAction) }

    fun closeForm() {
        showForm = false
        editIndex = null
        name = ""
        address = ""
        token = ""
        error = null
    }

    fun openAdd() {
        editIndex = null
        name = ""
        address = ""
        token = ""
        error = null
        showForm = true
    }

    fun openEdit(index: Int) {
        val pc = pcs.getOrNull(index) ?: return
        editIndex = index
        name = pc.name
        address = pc.url
        token = pc.token
        error = null
        showForm = true
    }

    fun savePc() {
        val idx = editIndex
        val trimmedName = name.trim()
        if (trimmedName.isEmpty() || pcs.indices.any { it != idx && pcs[it].name == trimmedName }) {
            error = "이름을 확인하세요"
            return
        }
        val url = normalizeUrl(address)
        if (url == null) {
            error = "Tailscale 주소(100.64~127.x.x, *.ts.net)나 https 주소만 쓸 수 있습니다"
            return
        }
        val trimmedToken = token.trim()
        if (trimmedToken.isEmpty()) {
            error = "토큰을 입력하세요"
            return
        }
        val pc = Pc(trimmedName, url, trimmedToken)
        val next = if (idx != null) pcs.toMutableList().also { it[idx] = pc } else pcs + pc
        vm.savePcs(next)
        closeForm()
    }

    val delIndex = deleteIndex
    val delPc = delIndex?.let { pcs.getOrNull(it) }
    if (delIndex != null && delPc != null) {
        AlertDialog(
            onDismissRequest = { deleteIndex = null },
            title = { Text("PC 삭제") },
            text = { Text("${delPc.name} PC를 삭제할까요?") },
            confirmButton = {
                TextButton(
                    onClick = {
                        vm.savePcs(pcs.filterIndexed { j, _ -> j != delIndex })
                        deleteIndex = null
                        closeForm()
                    },
                ) { Text("삭제") }
            },
            dismissButton = {
                TextButton(onClick = { deleteIndex = null }) { Text("취소") }
            },
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .imePadding()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        pcs.forEachIndexed { index, pc ->
            Row(
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f).padding(vertical = 4.dp)) {
                    Text(pc.name, style = MaterialTheme.typography.bodyLarge)
                    Text(
                        text = pc.url,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                TextButton(
                    onClick = { openEdit(index) },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Text("수정") }
                TextButton(
                    onClick = { deleteIndex = index },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Text("삭제") }
            }
        }
        OutlinedButton(
            onClick = { openAdd() },
            modifier = Modifier.heightIn(min = 48.dp),
        ) { Text("PC 추가") }
        if (showForm) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = if (editIndex == null) "PC 추가" else "PC 수정",
                    style = MaterialTheme.typography.titleMedium,
                )
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("이름") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = address,
                    onValueChange = { address = it },
                    label = { Text("주소") },
                    placeholder = { Text("100.x.y.z 또는 https://…") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Uri,
                        autoCorrectEnabled = false,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = token,
                    onValueChange = { token = it },
                    label = { Text("토큰") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Password,
                        autoCorrectEnabled = false,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
                error?.let {
                    Text(it, color = MaterialTheme.colorScheme.error)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { savePc() },
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) { Text("저장") }
                    TextButton(
                        onClick = { closeForm() },
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) { Text("취소") }
                }
            }
        }
        HorizontalDivider(Modifier.padding(vertical = 8.dp))
        Text("앱을 나갈 때 다시 켤 VPN", style = MaterialTheme.typography.titleMedium)
        OutlinedTextField(
            value = pkg,
            onValueChange = { pkg = it },
            label = { Text("패키지") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = action,
            onValueChange = { action = it },
            label = { Text("action") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Button(
            onClick = { vm.saveReturnVpn(pkg.trim(), action.trim()) },
            modifier = Modifier.heightIn(min = 48.dp),
        ) { Text("저장") }
    }
}
