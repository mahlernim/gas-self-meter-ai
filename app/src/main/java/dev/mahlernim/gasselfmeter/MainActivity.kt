package dev.mahlernim.gasselfmeter

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.ClipData
import android.content.ClipboardManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import java.math.BigDecimal
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

private val Teal = Color(0xFF006C67)
private val DeepTeal = Color(0xFF053F49)
private val Coral = Color(0xFFFF845F)
private val Paper = Color(0xFFF7F8F4)

/** A local confirmation can fill a stale portal display, but never replaces an actual portal value. */
internal fun currentSkensConfirmation(data: AppData, target: SelfReadTarget?): SubmissionRecord? {
    val current = target ?: return null
    val provider = Providers.get(data.profile.providerId)
    if (!provider.skens || SkensClient.contractKey(provider, current.contract) != data.profile.contract) return null
    if (current.serial.isBlank() || SkensClient.opaque(current.serial) != data.profile.meter) return null
    return data.submissions.lastOrNull { record ->
        record.status == "confirmed" && record.confirmationSource in setOf("provider_response", "readback") &&
            record.cycle == current.cycle && record.periodStart == current.start && record.periodEnd == current.end
    }
}
private val Ink = Color(0xFF192F32)
private val Muted = Color(0xFF526968)
private val Pale = Color(0xFFE4F0EB)
fun decimalText(value: Double?, digits: Int = 1): String = value?.let { String.format(Locale.KOREA, "%,.${digits}f", it) } ?: "아직 몰라요"

private fun submittedReadingText(value: Double): String =
    if (value.isFinite()) BigDecimal.valueOf(value).stripTrailingZeros().toPlainString() else decimalText(value)

object AppLinks {
    const val PLAY_STORE = "market://details?id=dev.mahlernim.gasselfmeter"
    const val TESTING_PAGE = "https://play.google.com/apps/testing/dev.mahlernim.gasselfmeter"
    const val TESTER_GROUP = "https://groups.google.com/g/gas-self-meter-ai"
    const val PRIVACY = "https://github.com/mahlernim/gas-self-meter-ai/blob/main/PRIVACY.md"
    const val SOURCE = "https://github.com/mahlernim/gas-self-meter-ai"
    const val ISSUES = "https://github.com/mahlernim/gas-self-meter-ai/issues"
}

class MainActivity : ComponentActivity() {
    // The tab a notification asked for, consumed once so a rotation cannot reapply it.
    private var destination by mutableStateOf<Int?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The app draws a light surface in either system theme, so the bars keep dark icons.
        // Left on the default the icons turn light in system dark mode and vanish on the background.
        val bars = SystemBarStyle.light(Color.Transparent.toArgb(), Color.Transparent.toArgb())
        enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
        destination = takeDestination(intent)
        setContent {
            MaterialTheme(colorScheme = lightColorScheme(primary = Teal, onPrimary = Color.White,
                primaryContainer = Pale, onPrimaryContainer = DeepTeal, secondary = Coral,
                secondaryContainer = Pale, onSecondaryContainer = Teal,
                background = Paper, onBackground = Ink, surface = Paper, onSurface = Ink,
                surfaceContainer = Color.White, surfaceContainerHigh = Color(0xFFEEF2EC), outline = Color(0xFF80938D))) {
                GasApp(destination = destination, onDestinationHandled = { destination = null })
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        destination = takeDestination(intent)
    }

    private fun takeDestination(intent: Intent?): Int? {
        val destination = intent?.getIntExtra(AppTabs.EXTRA, -1)
            ?.takeIf { it in AppTabs.METER..AppTabs.SUBMISSION }
        intent?.removeExtra(AppTabs.EXTRA)
        return destination
    }
}

/** Deletion targets travel as values so a concurrent sync cannot shift what the dialog removes. */
private sealed interface Confirmation {
    data object Erase : Confirmation
    data object Meter : Confirmation
    data class DeletePeriod(val period: UsagePeriod, val context: HistoryContext) : Confirmation
    data class DeleteObservation(val observation: Observation, val context: HistoryContext) : Confirmation
}

@Composable fun GasApp(vm: GasViewModel = viewModel(), destination: Int? = null, onDestinationHandled: () -> Unit = {}) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var started by remember { mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) }
    DisposableEffect(lifecycleOwner, vm) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> started = true
                Lifecycle.Event.ON_STOP -> started = false
                Lifecycle.Event.ON_RESUME -> vm.onForeground()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) vm.onForeground()
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val snackbar = remember { SnackbarHostState() }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var calibration by rememberSaveable { mutableStateOf<String?>(null) }
    var addHistory by rememberSaveable { mutableStateOf(false) }
    var editingStart by rememberSaveable { mutableStateOf<String?>(null) }
    var loginProviderId by rememberSaveable { mutableStateOf<String?>(null) }
    var confirmation by remember { mutableStateOf<Confirmation?>(null) }
    var restorePreview by remember { mutableStateOf<AppData?>(null) }
    var licenses by remember { mutableStateOf(false) }
    var diagnostics by remember { mutableStateOf(false) }
    var refreshConfirmation by remember { mutableStateOf(false) }
    var notificationPurpose by remember { mutableStateOf("calibration") }
    var pendingSubmissionSettings by remember { mutableStateOf<SubmissionSettings?>(null) }
    var submitValue by remember { mutableStateOf<Double?>(null) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    // The estimate rises through the day, so the clock keeps moving while the screen is visible.
    // It stops once the app is no longer started and catches up immediately on return.
    LaunchedEffect(started) { while (started) { now = System.currentTimeMillis(); delay(30_000) } }
    LaunchedEffect(destination) {
        if (destination != null) { tab = destination; onDestinationHandled() }
    }
    LaunchedEffect(vm.message) { vm.message?.let { snackbar.showSnackbar(it); vm.message = null } }
    val data = vm.data
    val estimate = remember(data, now) { Estimator.estimate(data, now) }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) vm.attempt {
            val snapshot = vm.data
            withContext(Dispatchers.IO) {
                context.contentResolver.openOutputStream(uri)?.use { it.write(DataCodec.encode(snapshot).toByteArray(Charsets.UTF_8)) } ?: error("파일을 열지 못했어요.")
            }
            vm.message = "기록을 내보냈어요. 로그인 정보는 포함하지 않았어요."
        }
    }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.attempt {
            restorePreview = withContext(Dispatchers.IO) {
                val raw = context.contentResolver.openInputStream(uri)?.use { String(it.readBytesLimited(2_000_000), Charsets.UTF_8) } ?: error("파일을 열지 못했어요.")
                DataCodec.decode(raw)
            }
        }
    }
    val notification = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (notificationPurpose == "submission") {
            vm.setSubmissionSettings((pendingSubmissionSettings ?: vm.data.submissionSettings).copy(reminder = granted))
            pendingSubmissionSettings = null
        }
        else vm.setReminder(granted, vm.data.profile.reminderDay, vm.data.profile.reminderHour)
        if (!granted) vm.message = "알림 권한이 꺼져 있어요. 기기 설정에서 허용할 수 있어요."
    }
    // Opening a link is not a storage transaction. Routing it through vm.attempt showed a progress
    // bar for a browser launch and refused outright while a sync was running.
    fun open(url: String) {
        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
            .onFailure { vm.message = "이 링크를 열 수 있는 앱이 없어요." }
    }
    fun openUpdate() {
        runCatching {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(AppLinks.PLAY_STORE)).setPackage("com.android.vending"))
        }.recoverCatching {
            if (it !is ActivityNotFoundException) throw it
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(AppLinks.TESTING_PAGE)))
        }.onFailure { vm.message = "Play 스토어나 브라우저를 열지 못했어요." }
    }

    Scaffold(containerColor = Paper, snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = { if (data.ready && !vm.storageError) NavigationBar(containerColor = Color.White) {
            listOf("검침" to Icons.Outlined.Speed, "제출" to Icons.Outlined.CloudUpload,
                "추이" to Icons.Outlined.BarChart, "설정" to Icons.Outlined.Settings).forEachIndexed { index, item ->
                NavigationBarItem(selected = tab == index, onClick = { tab = index }, icon = { Icon(item.second, null) }, label = { Text(item.first) })
            }
        } }
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            if (vm.reconnectRequired && data.ready) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("공급사에 다시 로그인해 주세요.", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                    TextButton(enabled = !vm.busy, onClick = {
                        loginProviderId = if (data.energyTalkConnection != null) "energytalk:${data.profile.providerId}" else data.profile.providerId
                        vm.dismissReconnect()
                    }) { Text("다시 연결") }
                }
            }
            if (vm.busy) {
                if (vm.progressTotal > 0) LinearProgressIndicator(progress = { (vm.progressCurrent.toFloat() / vm.progressTotal).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                else LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(vm.progress, Modifier.padding(horizontal = 24.dp, vertical = 8.dp), style = MaterialTheme.typography.bodySmall)
            }
            if (vm.storageError) {
                Page {
                    Title("기록을 보호하고 있어요", "저장 파일을 읽지 못했습니다. 기존 파일은 보존됩니다.")
                    ActionButton("백업 가져오기", Icons.Outlined.FileOpen) { importer.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) }
                    TextButton(onClick = { confirmation = Confirmation.Erase }) { Text("저장 데이터 초기화") }
                }
            } else if (!data.ready) {
                Welcome(vm.busy, { vm.manual(it) }, { loginProviderId = it }, { vm.loadDemo() }, { importer.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) }, ::open, { diagnostics = true })
            } else when (tab) {
                0 -> Dashboard(data, estimate, now, { calibration = decimalText(estimate.reading).takeIf { estimate.reading != null } ?: "" }, { tab = 2 }, { refreshConfirmation = true }, { label, value ->
                    val clip = ClipData.newPlainText(label, value).apply {
                        description.extras = android.os.PersistableBundle().apply {
                            putBoolean("android.content.extra.IS_SENSITIVE", true)
                        }
                    }
                    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
                    vm.message = "$label 복사됨"
                }, vm.busy)
                1 -> SubmissionPage(data, vm.selfReadTarget, now, estimate, vm.busy, vm::checkSubmissionStatus, { value -> submitValue = value }, { settings ->
                    if (!vm.busy && settings.reminder && !data.submissionSettings.reminder && Build.VERSION.SDK_INT >= 33 &&
                        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                        pendingSubmissionSettings = settings
                        notificationPurpose = "submission"
                        notification.launch(Manifest.permission.POST_NOTIFICATIONS)
                    } else vm.setSubmissionSettings(settings)
                })
                2 -> HistoryPage(data, { addHistory = true }, { period -> editingStart = period.start }, { period -> confirmation = Confirmation.DeletePeriod(period, HistoryContext(data.profile)) }, { observation -> confirmation = Confirmation.DeleteObservation(observation, HistoryContext(data.profile)) })
                3 -> SettingsPage(data, {
                    notificationPurpose = "calibration"
                    if (Build.VERSION.SDK_INT >= 33) notification.launch(Manifest.permission.POST_NOTIFICATIONS)
                    else vm.setReminder(true, data.profile.reminderDay, data.profile.reminderHour)
                }, { vm.setReminder(false, data.profile.reminderDay, data.profile.reminderHour) },
                    { day, hour -> vm.setReminder(data.profile.reminder, day, hour) }, vm::setReminderRepeatCount,
                    { loginProviderId = if (data.energyTalkConnection != null || data.cachedSelfRead?.contract?.bp?.startsWith("energytalk:") == true) "energytalk:${data.profile.providerId}" else data.profile.providerId }, { vm.forgetCredentials() },
                    { export.launch("gas-self-meter-${today()}.json") }, { importer.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) },
                    { confirmation = Confirmation.Meter }, { confirmation = Confirmation.Erase }, ::openUpdate, { licenses = true }, ::open, vm.busy, { diagnostics = true },
                    { loginProviderId = "energytalk:${data.profile.providerId}" })
            }
        }
    }
    if (refreshConfirmation) AlertDialog(onDismissRequest = { refreshConfirmation = false },
        title = { Text("공급사 정보 갱신") },
        text = { Text("${Providers.get(data.profile.providerId).name}에 로그인해 청구 이력, 계량기 정보, 검침 기간과 제출 상태를 갱신합니다.\n\n정보는 하루 한 번 자동으로 갱신중입니다. 새 청구서나 변경 사항을 지금 확인하려면 실행해주세요.") },
        confirmButton = { TextButton(onClick = { refreshConfirmation = false; vm.refresh() }) { Text("갱신 실행") } },
        dismissButton = { TextButton(onClick = { refreshConfirmation = false }) { Text("취소") } })
    calibration?.let { initial -> CalibrationDialog(initial, estimate, vm.busy, { calibration = null }) { value, result ->
        vm.calibrate(value) { error ->
            result(error)
            if (error == null) {
                // Include the newly saved observation before the next periodic clock tick.
                now = System.currentTimeMillis()
                calibration = null
            }
        }
    } }
    submitValue?.let { value ->
        val provider = Providers.get(data.profile.providerId)
        val submittedValue = SubmissionReading.floor(value)
        val valueText = decimalText(submittedValue, 0)
        AlertDialog(onDismissRequest = { submitValue = null }, title = { Text("검침값을 공급사에 입력할까요?") },
            text = { Text("${provider.name}에 $valueText m³를 입력합니다." +
                "\n\n소수점 아래 숫자는 제외하고 정수 지침을 제출해요." +
                "\n\n전송 직전에 기간과 기존 제출 여부를 다시 확인하며, 결과가 불확실하면 자동으로 다시 보내지 않습니다.") },
            confirmButton = { TextButton(onClick = { vm.submitReading(submittedValue); submitValue = null }) { Text("$valueText m³ 입력") } },
            dismissButton = { TextButton(onClick = { submitValue = null }) { Text("취소") } })
    }
    if (addHistory) HistoryDialog(vm.busy, close = { addHistory = false }) { start, end, value, result ->
        vm.addPeriod(start, end, value) { error -> result(error); if (error == null) addHistory = false }
    }
    data.periods.firstOrNull { it.manual && it.start == editingStart }?.let { original ->
        HistoryDialog(vm.busy, editing = original, close = { editingStart = null }) { start, end, value, result ->
            vm.editPeriod(original, start, end, value) { error -> result(error); if (error == null) editingStart = null }
        }
    }
    loginProviderId?.let { providerId ->
        val connectionProvider = Providers.get(providerId.removePrefix("energytalk:"))
        if (providerId.startsWith("energytalk:") || (connectionProvider.energyTalk && !connectionProvider.automatic)) {
            EnergyTalkProviderDialog(connectionProvider, { loginProviderId = null }) { connection, snapshot ->
                loginProviderId = null
                vm.connectEnergyTalk(connection, snapshot)
            }
        } else if (connectionProvider.gasapp) {
            Dialog(onDismissRequest = {}, properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false, usePlatformDefaultWidth = false)) {
                Surface(Modifier.fillMaxWidth().padding(16.dp).heightIn(max = 640.dp), shape = RoundedCornerShape(24.dp), color = Paper) {
                    GasappConnectScreen(providerId, { session, account ->
                        loginProviderId = null
                        vm.connectGasapp(session, account)
                    }, { loginProviderId = null })
                }
            }
        } else LoginDialog(Providers.get(providerId), vm.busy, vm.progress, vm.progressCurrent, vm.progressTotal, vm.contracts, vm.loginError,
            { if (!vm.busy) { loginProviderId = null; vm.cancelLogin() } },
            { u, p, remember -> vm.login(providerId, u, p, remember) }, { vm.selectContract(it) }, ::open, { diagnostics = true })
    }
    LaunchedEffect(data.profile.syncTime) { if (data.profile.syncTime != null && vm.contracts.isEmpty()) loginProviderId = null }
    confirmation?.let { action ->
        var actionError by remember(action) { mutableStateOf<String?>(null) }
        val title = when (action) {
            Confirmation.Erase -> "기기의 모든 기록을 지울까요?"
            Confirmation.Meter -> "새 계량기로 시작할까요?"
            else -> "이 기록을 삭제할까요?"
        }
        val text = when (action) {
            Confirmation.Erase -> "로그인 정보, 사용 이력, 확인 기록과 알림 설정을 지워요. 필요한 기록은 먼저 내보내 주세요."
            Confirmation.Meter -> "이전 실측은 보관하고 새 계량기의 숫자로 다시 시작해요. 작년 사용 이력은 계절 추정에 계속 활용해요."
            else -> "삭제한 기록은 추정에 사용하지 않아요."
        }
        // Deletes report back so a target changed by a concurrent sync says so instead of closing
        // silently or removing whatever now sits at the same position.
        val finish: (String?) -> Unit = { error -> actionError = error; if (error == null) confirmation = null }
        AlertDialog(onDismissRequest = { if (!vm.busy) confirmation = null }, title = { Text(title) }, text = { Column {
            Text(text)
            actionError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        } },
            confirmButton = { TextButton(onClick = {
                when (action) {
                    Confirmation.Meter -> vm.resetMeter { error -> actionError = error; if (error == null) { tab = 0; confirmation = null } }
                    Confirmation.Erase -> { vm.erase(); tab = 0; confirmation = null }
                    is Confirmation.DeletePeriod -> vm.deletePeriod(action.period, action.context, finish)
                    is Confirmation.DeleteObservation -> vm.deleteObservation(action.observation, action.context, finish)
                }
            }, enabled = !vm.busy) { Text(if (action == Confirmation.Meter) "새로 시작" else "삭제") } },
            dismissButton = { TextButton(onClick = { confirmation = null }, enabled = !vm.busy) { Text("취소") } })
    }
    restorePreview?.let { preview ->
        var error by remember(preview) { mutableStateOf<String?>(null) }
        AlertDialog(onDismissRequest = { if (!vm.busy) restorePreview = null }, title = { Text("백업 기록으로 바꿀까요?") },
            text = { Column { Text("사용 이력 ${preview.periods.size}개와 확인 기록 ${preview.observations.size}개를 가져와요. 현재 기록은 대체되며 로그인 정보는 가져오지 않아요."); error?.let { Text(it, color = MaterialTheme.colorScheme.error) } } },
            confirmButton = { TextButton(enabled = !vm.busy, onClick = { vm.restore(preview) { result -> error = result; if (result == null) { restorePreview = null; tab = 0 } } }) { Text("복원") } },
            dismissButton = { TextButton(enabled = !vm.busy, onClick = { restorePreview = null }) { Text("취소") } })
    }
    if (licenses) {
        var sections by remember { mutableStateOf<List<Triple<String, String, String>>>(emptyList()) }
        var loadError by remember { mutableStateOf<String?>(null) }
        LaunchedEffect(Unit) {
            try { sections = withContext(Dispatchers.IO) { listOf(
                Triple("이 앱", "MIT 라이선스로 제공되는 앱 코드의 원문입니다.", "LICENSE.txt"),
                Triple("AndroidX, Kotlin, OkHttp 등", "Apache License 2.0을 사용하는 주요 구성요소의 원문입니다.", "APACHE-2.0.txt"),
                Triple("jsoup", "웹 문서 분석에 사용하는 jsoup의 MIT 라이선스 원문입니다.", "JSOUP-LICENSE.txt"),
                Triple("저작권 및 구성요소 고지", "앱에 포함된 구성요소와 출처에 관한 상세 고지입니다.", "NOTICE.md")
            ).map { (title, summary, asset) ->
                Triple(title, summary, context.assets.open(asset).bufferedReader().use { it.readText().trim() })
            } } } catch (e: Exception) { if (e is CancellationException) throw e; loadError = "라이선스를 읽지 못했어요. 다시 열어 주세요." }
        }
        AlertDialog(onDismissRequest = { licenses = false }, title = { Text("오픈소스 라이선스") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(18.dp)) {
                    Text("이 앱이 사용하는 오픈소스 구성요소와 라이선스 원문을 확인할 수 있어요.", color = Muted)
                    if (sections.isEmpty()) Text(loadError ?: "라이선스를 읽는 중이에요.")
                    // Four full licence texts at once made this one very long scroll. Each opens on
                    // demand instead; the titles and summaries stay visible.
                    sections.forEachIndexed { index, section ->
                        if (index > 0) HorizontalDivider()
                        var open by rememberSaveable(section.first) { mutableStateOf(false) }
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(section.first, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium)
                            Text(section.second, color = Muted, style = MaterialTheme.typography.bodySmall)
                            TextButton(onClick = { open = !open }, contentPadding = PaddingValues(0.dp)) {
                                Text(if (open) "원문 접기" else "원문 보기", style = MaterialTheme.typography.bodySmall)
                                Icon(if (open) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null, Modifier.size(18.dp))
                            }
                            if (open) Text(section.third, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { licenses = false }) { Text("닫기") } })
    }
    if (diagnostics) {
        var report by remember { mutableStateOf<String?>(null) }
        var diagnosticBusy by remember { mutableStateOf(true) }
        val diagnosticScope = rememberCoroutineScope()
        LaunchedEffect(Unit) { report = withContext(Dispatchers.IO) { Diagnostics.report(context) }; diagnosticBusy = false }
        AlertDialog(onDismissRequest = { if (!diagnosticBusy) diagnostics = false }, title = { Text("진단 기록") },
            text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("서버로 자동 전송하지 않습니다.")
                Text("계정·비밀번호·청구 내용은 제외하며 오류 단계와 코드만 기기에 최대 100건 보관해요. 복사한 내용을 확인하고 오류 신고에 붙여 주세요.", style = MaterialTheme.typography.bodySmall)
                Text(report ?: "진단 기록을 읽는 중이에요.", style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                TextButton(enabled = !diagnosticBusy, onClick = {
                    diagnosticBusy = true
                    diagnosticScope.launch {
                        try { report = withContext(Dispatchers.IO) { Diagnostics.clear(context); Diagnostics.report(context) } }
                        catch (e: Exception) { if (e is CancellationException) throw e; report = readableError(e) }
                        finally { diagnosticBusy = false }
                    }
                }) { Text("기록 지우기") }
                TextButton(enabled = !diagnosticBusy && report != null, onClick = {
                    report?.let { AlphaFeedback.share(context, it) }
                }) { Text("피드백 초안 보내기") }
            } },
            confirmButton = { TextButton(enabled = !diagnosticBusy && report != null, onClick = {
                context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("진단 기록", report))
                vm.message = "진단 기록을 복사했어요. 내용을 확인한 뒤 오류 신고에 붙여 주세요."
            }) { Text("복사") } },
            dismissButton = { TextButton(enabled = !diagnosticBusy, onClick = { diagnostics = false }) { Text("닫기") } })
    }
}

@Composable private fun Page(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(top = 20.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(16.dp), content = content)
}
@Composable private fun Title(title: String, subtitle: String? = null) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold, color = Ink)
        if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = Muted)
    }
}
@Composable private fun SurfaceCard(content: @Composable ColumnScope.() -> Unit) {
    Card(shape = RoundedCornerShape(16.dp), colors = CardDefaults.cardColors(containerColor = Color.White), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
    }
}
@Composable private fun ActionButton(text: String, icon: ImageVector, enabled: Boolean = true, onClick: () -> Unit) {
    Button(onClick = onClick, enabled = enabled, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp), shape = RoundedCornerShape(12.dp)) {
        Icon(icon, null, Modifier.size(20.dp)); Spacer(Modifier.width(10.dp)); Text(text, fontWeight = FontWeight.SemiBold)
    }
}
@Composable private fun Badge(text: String, color: Color = Pale) {
    Text(text, Modifier.clip(RoundedCornerShape(8.dp)).background(color).padding(horizontal = 10.dp, vertical = 5.dp), color = DeepTeal, style = MaterialTheme.typography.labelMedium)
}
@Composable private fun Hint(icon: ImageVector, text: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.Top) {
        Icon(icon, null, Modifier.size(22.dp), tint = Teal)
        Text(text, style = MaterialTheme.typography.bodyMedium, color = Muted)
    }
}

@Composable private fun Welcome(busy: Boolean, onManual: (String) -> Unit, onLogin: (String) -> Unit, onDemo: () -> Unit, onImport: () -> Unit, open: (String) -> Unit, diagnostics: () -> Unit) {
    var alphaLab by remember { mutableStateOf(false) }
    var region by rememberSaveable { mutableStateOf("부산") }
    var providerId by rememberSaveable { mutableStateOf("busan") }
    if (alphaLab) AlphaConnectionsDialog(providerId, onDismiss = { alphaLab = false })
    Page {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Image(painterResource(R.drawable.ic_app_logo), null, Modifier.size(56.dp).clip(RoundedCornerShape(16.dp)))
            Column { Text("똑똑", fontSize = 25.sp, fontWeight = FontWeight.ExtraBold); Text("자가검침 AI", color = Muted, style = MaterialTheme.typography.labelLarge) }
        }
        Title("일주일에 한 번,\n우리 집 가스를 알아가요", "작년의 계절 흐름과 직접 확인한 숫자로\n오늘의 사용량을 가늠해요.")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { Badge("센서 없이"); Badge("기기 안에서 계산"); Badge("주 1회 확인") }
        SurfaceCard {
            Text("어디에 살고 계신가요?", fontWeight = FontWeight.Bold, fontSize = 18.sp)
            Choice("지역", region, Providers.regions) { value ->
                region = value
                if (Providers.all.none { it.id == providerId && (value in it.regions || it.id == "other") }) providerId = ""
            }
            val providers = Providers.all.filter { region in it.regions || it.id == "other" }
            val provider = providers.find { it.id == providerId }
            Choice("도시가스 공급사", provider?.name ?: "공급사를 선택해 주세요", providers.map { it.name }) { name -> providerId = providers.first { it.name == name }.id }
            if (provider == null) {
                Text("청구서에 적힌 공급사를 선택해 주세요. 같은 지역에서도 주소에 따라 공급사가 달라요.", color = Muted)
            } else if (provider.automatic || provider.energyTalk) {
                Hint(Icons.Outlined.CloudDownload, if (provider.gasapp) "가스앱 본인인증으로 ${provider.name} 사용 계약과 청구 이력을 가져와요." else if (provider.energyTalk) "에너지톡 공식 로그인으로 주소를 선택하고 청구 이력을 가져와요." else "${provider.name} 계정으로 청구 이력을 가져올 수 있어요.")
                ActionButton("${provider.name} 연결하기", Icons.Outlined.Login, !busy) { onLogin(providerId) }
                if (provider.gasapp && provider.energyTalk) TextButton(onClick = { onLogin("energytalk:$providerId") }, enabled = !busy) { Text("에너지톡으로 연결") }
                TextButton(onClick = { onManual(providerId) }, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("로그인 없이 직접 시작") }
            } else {
                Hint(Icons.Outlined.EditNote, "청구서의 사용량과 계량기 숫자를 기록하면 추정과 알림을 이용할 수 있어요.")
                if (provider.gasapp) Text("가스앱에서 확인한 과거 사용량을 입력할 수 있어요.", style = MaterialTheme.typography.bodySmall, color = Muted)
                ActionButton("직접 입력으로 시작", Icons.Outlined.ArrowForward, !busy) { onManual(providerId) }
                TextButton(onClick = { open(provider.website) }) { Text("${provider.websiteLabel}에서 확인") }
            }
        }
        Hint(Icons.Outlined.Lock, "로그인 정보와 사용 기록은 기기에 암호화해 보관해요. 별도 서버나 광고·분석 도구를 사용하지 않아요.")
        TextButton(onClick = diagnostics) { Text("진단 기록") }
        TextButton(onClick = { alphaLab = true }, enabled = !busy) { Text("공급사 추가 조회") }
        Text("계량기 보고 보정하기는 실측값을 저장해요. 공급사 제출은 제출 탭에서 진행해요.", color = Muted, style = MaterialTheme.typography.bodySmall)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
            TextButton(onClick = onDemo, enabled = !busy) { Text("예시로 둘러보기") }
            TextButton(onClick = onImport, enabled = !busy) { Text("백업 가져오기") }
        }
    }
}

@Composable private fun Dashboard(data: AppData, estimate: Estimate, now: Long, onCheck: () -> Unit, onHistory: () -> Unit, onRefresh: () -> Unit, copyInfo: (String, String) -> Unit, busy: Boolean) {
    val provider = Providers.get(data.profile.providerId)
    val latest = data.periods.filter { it.meter == data.profile.meter && it.current != null && dayStart(it.last.plusDays(1)) <= now }.maxByOrNull { it.end }
    val usage = if (latest?.current != null && estimate.reading != null) (estimate.reading - latest.current).takeIf { it >= 0 } else null
    val cost = if (usage != null && latest?.unitCost != null) usage * latest.unitCost + (latest.baseCost ?: 0.0) else null
    Page {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) { Text("똑똑 자가검침 AI", fontWeight = FontWeight.ExtraBold, fontSize = 24.sp); Text("${today().format(DateTimeFormatter.ofPattern("M월 d일 EEEE", Locale.KOREAN))}", color = Muted, style = MaterialTheme.typography.bodySmall) }
            Image(painterResource(R.drawable.ic_app_logo), "똑똑 앱 아이콘", Modifier.size(48.dp).clip(CircleShape))
        }
        if (data.profile.meter == "demo") Badge("예시 데이터 · 실제 우리 집 기록이 아니에요", Color(0xFFFFE5D9))
        Text(provider.name, color = Muted, style = MaterialTheme.typography.labelLarge)
        Card(shape = RoundedCornerShape(28.dp), colors = CardDefaults.cardColors(containerColor = DeepTeal), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth().padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text("AI 추정 지침", color = Color(0xFFC1E1D9), style = MaterialTheme.typography.titleMedium)
                if (estimate.reading != null) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.Center) {
                        Text(decimalText(estimate.reading), Modifier.weight(1f, false), fontSize = 42.sp, fontWeight = FontWeight.Bold, color = Color.White, lineHeight = 44.sp)
                        Text("m³", color = Color(0xFFC1E1D9), modifier = Modifier.padding(bottom = 6.dp))
                    }
                } else Text(if (estimate.ageDays == null) "숫자를 한 번\n알려주세요" else "추정에 필요한\n이력을 모아요", color = Color.White, fontSize = 30.sp, fontWeight = FontWeight.Bold)
                Button(onClick = onCheck, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp), colors = ButtonDefaults.buttonColors(containerColor = Coral, contentColor = DeepTeal), shape = RoundedCornerShape(14.dp)) {
                    Icon(Icons.Outlined.FactCheck, null); Spacer(Modifier.width(8.dp)); Text("계량기 보고 보정하기", fontWeight = FontWeight.Bold)
                }
            }
        }
        SurfaceCard {
            Text("이번 검침 기간", fontWeight = FontWeight.Bold, fontSize = 18.sp)
            if (latest != null) Text("${latest.last.plusDays(1)}부터 오늘까지", color = Muted, style = MaterialTheme.typography.bodySmall)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Text("사용량 추정", color = Muted, style = MaterialTheme.typography.labelLarge)
                    Text(if (usage == null) "확인 필요" else "${decimalText(usage)} m³", fontWeight = FontWeight.Bold, fontSize = 23.sp)
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Text("하루 사용량 추정", color = Muted, style = MaterialTheme.typography.labelLarge)
                    Text(if (estimate.daily == null) "이력 필요" else "${decimalText(estimate.daily, 2)} m³", fontWeight = FontWeight.Bold, fontSize = 23.sp)
                }
            }
            if (cost != null) {
                HorizontalDivider(color = Pale)
                Text("현재까지 추정 요금 ${decimalText(cost, 0)}원", fontWeight = FontWeight.Medium)
                Text("최근 청구서의 단가·기본료·부가세를 적용한 참고값이에요. 요금 변경, 할인, 정산에 따라 실제 청구액과 달라져요.", color = Muted, style = MaterialTheme.typography.bodySmall)
            } else if (latest == null) Text("기간별 지침이 있는 청구 이력을 연결하면 이번 기간 사용량도 보여드려요.", color = Muted, style = MaterialTheme.typography.bodySmall)
        }
        PredictionErrorCard(data, now)
        val planned = data.profile.plannedDate?.let(LocalDate::parse)?.takeIf { it >= today() && it <= today().plusDays(45) }
        if (planned != null) {
            val future = Estimator.estimate(data, dayStart(planned), now)
            SurfaceCard {
                Text("당월 검침일 ${planned.monthValue}월 ${planned.dayOfMonth}일(${ChronoUnit.DAYS.between(today(), planned)}일 남았어요)", fontWeight = FontWeight.Bold)
                Text(if (future.reading != null) "예상 누적 지침 ${decimalText(future.reading)} m³" else "현재 정보로 다음 지침을 추정하기 어려워요.", color = Muted)
                val futureUsage = if (latest?.current != null && future.reading != null) (future.reading - latest.current).takeIf { it >= 0 } else null
                val futureCost = if (futureUsage != null && latest?.unitCost != null) futureUsage * latest.unitCost + (latest.baseCost ?: 0.0) else null
                if (futureCost != null) Text("예상 당월 요금 ${decimalText(futureCost, 0)}원", fontWeight = FontWeight.SemiBold)
            }
        }
        HouseholdInfoCard(data, onRefresh, copyInfo, busy)
        Hint(Icons.Outlined.EventAvailable, when {
            estimate.ageDays == null -> "계량기의 누적 숫자를 입력해 주세요. 작년 이력도 있으면 바로 추정할 수 있어요."
            estimate.ageDays >= 7 -> "최근 확인 기준 ${estimate.ageDays}일이 지났어요. 이번 주 숫자를 확인해 주세요."
            else -> "최근 확인 기준 ${estimate.ageDays}일 전. 일주일에 한 번 실제 숫자를 알려주세요."
        })
        TextButton(onClick = onHistory, modifier = Modifier.fillMaxWidth()) { Text("사용 추이 보기"); Icon(Icons.Outlined.ChevronRight, null) }
    }
}

@Composable private fun HouseholdInfoCard(data: AppData, onRefresh: () -> Unit, copyInfo: (String, String) -> Unit, busy: Boolean) {
    val items = householdInfo(data)
    if (items.isEmpty() && data.profile.syncTime == null) return
    Card(shape = RoundedCornerShape(16.dp), colors = CardDefaults.cardColors(containerColor = Color.White), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            Text("우리 집 정보", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(bottom = 4.dp))
            items.forEach { (label, value) ->
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).padding(vertical = 5.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(label, color = Muted, style = MaterialTheme.typography.labelMedium)
                        Text(value, style = MaterialTheme.typography.bodyMedium)
                    }
                    IconButton(onClick = { copyInfo(label, value) }, modifier = Modifier.size(48.dp)) {
                        Icon(Icons.Outlined.ContentCopy, "$label 복사", Modifier.size(18.dp), tint = Teal)
                    }
                }
            }
            data.profile.syncTime?.let { time ->
                if (items.isNotEmpty()) HorizontalDivider(color = Pale, modifier = Modifier.padding(top = 4.dp))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("최근 조회\n${dateOf(time)}", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = Muted)
                    TextButton(onClick = onRefresh, enabled = !busy) {
                        Icon(Icons.Outlined.Refresh, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("공급사 정보 갱신")
                    }
                }
            }
        }
    }
}

@Composable private fun PredictionErrorCard(data: AppData, now: Long) {
    val summary = remember(data.observations, data.profile.meter, now) { PredictionErrors.summarize(data, now) }
    SurfaceCard {
        Text("실측과 추정의 차이", fontWeight = FontWeight.Bold, fontSize = 18.sp)
        if (summary == null) {
            Text("서로 다른 날의 실측과 확인 전 추정이 3회 이상 쌓이면 보여드려요.", color = Muted, style = MaterialTheme.typography.bodySmall)
        } else {
            Text("평균 차이 ${decimalText(summary.meanAbsoluteError)} m³ · 최대 ${decimalText(summary.maxAbsoluteError)} m³", fontWeight = FontWeight.Medium)
            Text("${summary.firstCheckDate} ~ ${summary.lastCheckDate} · ${summary.sampleCount}회 비교", color = Muted, style = MaterialTheme.typography.bodySmall)
        }
        Text("최근 90일 중 최대 12일의 기록이에요. 확인 간격과 당시 모델이 달라 현재 오차 범위나 제출 안전성을 보장하지 않아요.", color = Muted, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable private fun SubmissionPage(data: AppData, target: SelfReadTarget?, now: Long, estimate: Estimate, busy: Boolean,
    refresh: () -> Unit, submit: (Double) -> Unit,
    changeSettings: (SubmissionSettings) -> Unit) {
    val settings = data.submissionSettings
    val provider = Providers.get(data.profile.providerId)
    val demo = data.profile.meter == "demo"
    val supported = provider.passwordConnection || provider.gasapp || provider.energyTalk
    val connected = data.energyTalkConnection != null || (if (provider.gasapp) data.gasappConnection != null else data.credentials != null)
    if (!demo && (!supported || !connected)) {
        val context = LocalContext.current
        Page {
            Title(if (supported) "공급사 연결이 필요해요" else "앱에서 제출을 지원하지 않아요")
            Text(if (supported) "설정의 다시 연결에서 계정을 연결하고 로그인 정보를 저장해 주세요. 연결 전에는 앱에서 조회·제출·제출 알림을 실행하지 않아요."
                else "${provider.name}는 사용량과 실측을 직접 기록할 수 있어요. 검침값 제출은 공식 고객센터를 이용해 주세요.")
            ActionButton(provider.websiteLabel, Icons.Outlined.OpenInNew) {
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(provider.website)))
            }
        }
        return
    }
    val useGasapp = data.gasappConnection != null
    val gasappTarget = data.cachedGasappTarget
    val decision = remember(data, target, gasappTarget, now) {
        if (data.energyTalkConnection != null) EnergyTalkSubmissionPolicy.decide(data, target, now, automatic = false)
        else if (provider.samchully) SamchullySubmissionPolicy.decide(data, target, now, automatic = false)
        else if (provider.direct) DirectSubmissionPolicy.decide(data, target, now, automatic = false)
        else if (provider.gasapp) GasappSubmissionPolicy.decide(data, gasappTarget, now, automatic = false)
        else SubmissionPolicy.decide(data, target, now, automatic = false)
    }
    val hasTarget = if (useGasapp) gasappTarget != null else target != null
    val periodStart = if (useGasapp) gasappTarget?.start else target?.start
    val periodEnd = if (useGasapp) gasappTarget?.end else target?.end
    val submitted = if (useGasapp) gasappTarget?.submitted == true else target?.submitted == true
    val submittedValue = if (useGasapp) gasappTarget?.submittedValue else target?.submittedValue
    val localConfirmed = if (submitted || useGasapp) null else currentSkensConfirmation(data, target)
    val demoDate = dateOf(now)
    val demoValue = if (demo) estimate.reading?.let(SubmissionReading::floor) else null
    Page {
        Title("자가검침 제출", "기간과 숫자를 확인해 직접 제출하거나, 조건을 정해 마지막 날 자동으로 제출해요.")
        if (demo) Badge("예시 데이터 · 실제로 제출되지 않아요")
        SurfaceCard {
            Text("당월지침 제출", fontWeight = FontWeight.Bold, fontSize = 18.sp)
            if (demo) {
                val month = YearMonth.from(demoDate)
                Text("${month.atDay(20)} ~ ${month.atDay(25)}", color = Muted, style = MaterialTheme.typography.bodySmall)
                Text(demoValue?.let { "입력 예정 ${decimalText(it, 0)} m³" } ?: "입력할 숫자를 계산하는 중", fontSize = 28.sp, fontWeight = FontWeight.Bold)
                Text("최근 실측 7일 전 · 기존 제출 없음", color = Muted, style = MaterialTheme.typography.bodySmall)
                Text("소수점 아래 숫자는 제외하고 정수 지침을 제출해요.", color = Muted, style = MaterialTheme.typography.bodySmall)
                ActionButton(demoValue?.let { "${decimalText(it, 0)} m³ 직접 제출" } ?: "직접 제출", Icons.Outlined.CloudUpload, false) {}
            } else if (!hasTarget) {
                Text("공급사에서 검침 기간을 확인해 주세요.", color = Muted)
            } else {
                if (periodStart != null && periodEnd != null) Text("$periodStart ~ $periodEnd", color = Muted, style = MaterialTheme.typography.bodySmall)
                when {
                    submitted -> Text(submittedValue?.let { "입력 완료 · ${submittedReadingText(it)} m³" } ?: "입력 완료", fontSize = 24.sp, fontWeight = FontWeight.Bold, color = Teal)
                    localConfirmed != null -> Text("입력 완료 · ${submittedReadingText(localConfirmed.value)} m³", fontSize = 24.sp, fontWeight = FontWeight.Bold, color = Teal)
                    decision.value != null -> Text("입력 예정 ${decimalText(SubmissionReading.floor(decision.value), 0)} m³", fontSize = 28.sp, fontWeight = FontWeight.Bold)
                    else -> Text("아직 입력할 수 없어요", fontSize = 23.sp, fontWeight = FontWeight.Bold)
                }
            }
            if (!demo) {
                Text(decision.reason, color = Muted, style = MaterialTheme.typography.bodySmall)
                ActionButton("검침 기간과 제출 상태 새로 확인", Icons.Outlined.Refresh, !busy, refresh)
                if (decision.allowed && decision.value != null) {
                    Text("소수점 아래 숫자는 제외하고 정수 지침을 제출해요.", color = Muted, style = MaterialTheme.typography.bodySmall)
                    val value = SubmissionReading.floor(decision.value)
                    ActionButton("${decimalText(value, 0)} m³ 직접 제출", Icons.Outlined.CloudUpload, !busy) { submit(value) }
                }
            }
        }
        SettingsSection("자가검침 자동제출") {
            if (provider.automaticSubmission && data.energyTalkConnection == null) {
                SettingToggle("자가검침 자동제출", "기간내 제출을 깜빡하면 AI가 자동으로 대신 제출해요.", Icons.Outlined.AutoAwesome,
                    settings.automatic) { changeSettings(settings.copy(automatic = it)) }
                SettingToggle("최근 실측이 있을 때만", "보정한지 오래된 경우 자동제출하지 않아요.", Icons.Outlined.FactCheck,
                    settings.requireRecentCheck) { changeSettings(settings.copy(requireRecentCheck = it)) }
                if (settings.requireRecentCheck) SettingChoice("허용 기간", "${settings.recentDays}일 이내", Icons.Outlined.DateRange, (1..30).map { "${it}일 이내" }) {
                    changeSettings(settings.copy(recentDays = it.substringBefore("일").toInt()))
                }
                if (settings.automatic && data.credentials == null && data.gasappConnection == null && data.energyTalkConnection == null && !demo) Text("자동 제출을 사용하려면 설정에서 로그인 정보를 저장해 주세요.", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            } else Text("이 공급사는 직접 제출만 지원해요.", color = Muted, modifier = Modifier.padding(12.dp))
        }
        SettingsSection("제출 알림") {
            SettingToggle("제출 알림", "검침 기간 중 미제출 상태일 때 매일 알려드려요.", Icons.Outlined.NotificationsActive,
                settings.reminder) { changeSettings(settings.copy(reminder = it)) }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(Modifier.weight(1f)) {
                    Choice("시", "${settings.reminderHour}시", (0..23).map { "${it}시" }) { changeSettings(settings.copy(reminderHour = it.removeSuffix("시").toInt())) }
                }
                Column(Modifier.weight(1f)) {
                    Choice("분", "${settings.reminderMinute}분", (0..59).map { "${it}분" }) { changeSettings(settings.copy(reminderMinute = it.removeSuffix("분").toInt())) }
                }
            }
            Text("한국 시간 기준 · 공급사에서 제출 완료를 확인하면 알림을 멈춰요.", modifier = Modifier.padding(12.dp), color = Muted, style = MaterialTheme.typography.bodySmall)
        }
        Hint(Icons.Outlined.Security, "자동 제출은 마지막 날에만 실행됩니다. 공급사 상태, 이전 검침값, 최근 실측 시점과 중복 전송 기록을 확인하고 조건이 하나라도 맞지 않으면 보내지 않아요.")
        if (data.submissions.isNotEmpty()) Text("최근 입력 결과", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        data.submissions.sortedByDescending { it.attemptedAt }.take(5).forEach { record ->
            SurfaceCard {
                Text("${record.periodStart} ~ ${record.periodEnd}", color = Muted, style = MaterialTheme.typography.labelMedium)
                Text("${submittedReadingText(record.value)} m³", fontSize = 22.sp, fontWeight = FontWeight.Bold)
                Text(record.detail, color = if (record.status == "confirmed") Teal else Muted, style = MaterialTheme.typography.bodySmall)
                if (record.status in setOf("pending", "uncertain")) {
                    TextButton(onClick = refresh, enabled = !busy) { Text("등록 여부 다시 확인") }
                }
            }
        }
    }
}

@Composable private fun HistoryPage(data: AppData, add: () -> Unit, edit: (UsagePeriod) -> Unit, delete: (UsagePeriod) -> Unit, deleteObservation: (Observation) -> Unit) {
    val historyMonth = YearMonth.from(today())
    val months = remember(data.periods, data.gasappBills, data.samchullyBills, data.energyTalkBills, data.directBills, data.profile.providerId, historyMonth) { HistorySummary.through(data, historyMonth).dropWhile { it.usage == null && it.billedAmount == null }.dropLastWhile { it.usage == null && it.billedAmount == null } }
    var selectedMonth by rememberSaveable { mutableStateOf<String?>(null) }
    val selected = months.find { it.month.toString() == selectedMonth }
    val chartScroll = rememberScrollState(Int.MAX_VALUE)
    // Land on the newest month once the bars have been measured. Re-running on every maxValue
    // change pulled the view back while the user was looking at an earlier year.
    var chartPlaced by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(chartScroll.maxValue) {
        if (!chartPlaced && chartScroll.maxValue > 0) { chartScroll.scrollTo(chartScroll.maxValue); chartPlaced = true }
    }
    Page {
        Title("사용 추이")
        if (months.isNotEmpty()) SurfaceCard {
            val max = months.mapNotNull { it.usage }.maxOrNull()?.coerceAtLeast(1.0) ?: 1.0
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val columnWidth = maxWidth / months.size.coerceAtMost(13)
                Row(Modifier.fillMaxWidth().height(156.dp).horizontalScroll(chartScroll), verticalAlignment = Alignment.Bottom) {
                    months.forEach { point ->
                        val chosen = selectedMonth == point.month.toString()
                        val description = buildString {
                            append("${point.month.year}년 ${point.month.monthValue}월, ")
                            append(point.usage?.let { "사용량 ${decimalText(it)} 세제곱미터" } ?: "사용 이력 없음")
                            point.billedAmount?.let { append(", 청구월 합계 ${decimalText(it, 0)}원") }
                        }
                        Column(Modifier.width(columnWidth).clickable { selectedMonth = point.month.toString() }
                            .semantics { contentDescription = description }, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(7.dp)) {
                            Box(Modifier.height(112.dp).fillMaxWidth().padding(horizontal = 3.dp), contentAlignment = Alignment.BottomCenter) {
                                Box(Modifier.fillMaxWidth().height(((point.usage ?: 0.0) / max * 112).dp.coerceAtLeast(3.dp))
                                    .clip(RoundedCornerShape(topStart = 4.dp, topEnd = 4.dp))
                                    .background(if (point.usage == null) Color(0xFFDCE2DC) else if (chosen) Coral else Teal))
                            }
                            Text("${point.month.monthValue}", fontSize = 10.sp, lineHeight = 12.sp, color = if (chosen) Ink else Muted)
                            Text(if (point.month.monthValue == 1 || point == months.first()) "${point.month.year}" else "", modifier = Modifier.height(12.dp), fontSize = 8.sp, lineHeight = 10.sp, color = Muted)
                        }
                    }
                }
            }
            if (selected != null) {
                HorizontalDivider()
                Text("${selected.month.year}년 ${selected.month.monthValue}월", fontWeight = FontWeight.Bold)
                Text(selected.usage?.let { "사용량 ${decimalText(it)} m³" } ?: "사용량 이력 없음", color = if (selected.usage == null) Muted else Ink)
                Text(selected.billedAmount?.let { "가스비 ${decimalText(it, 0)}원 · 해당 청구월의 실제 합계" } ?: "가스비 정보 없음", color = Muted, style = MaterialTheme.typography.bodySmall)
            } else Text("막대를 누르면 월별 사용량과 가스비를 볼 수 있어요.", style = MaterialTheme.typography.bodySmall, color = Muted)
            Text(if (data.gasappBills.isEmpty()) "m³ · 월별 환산 사용량 · 회색은 이력 없음" else "m³ · 월별 사용량 · 회색은 이력 없음", style = MaterialTheme.typography.bodySmall, color = Muted)
        }
        ActionButton("과거 사용량 추가", Icons.Outlined.Add, onClick = add)
        Hint(Icons.Outlined.Lightbulb, "작년 같은 달과 앞뒤 달의 이력이 있으면 좋아요. 청구월보다 실제 사용 기간을 정확히 입력해 주세요.")
        if (data.periods.isEmpty() && data.gasappBills.isEmpty() && data.samchullyBills.isEmpty() && data.energyTalkBills.isEmpty() && data.directBills.isEmpty()) EmptyNote("아직 사용 이력이 없어요", "공급사 홈페이지나 청구서에서 과거 사용량을 확인해 입력해 주세요.")
        if (data.gasappBills.isNotEmpty()) Text("공급사 청구 사용량은 참고용이에요. 계량기 지침 추정에는 확인된 지침 차이와 직접 확인한 숫자를 사용해요.", style = MaterialTheme.typography.bodySmall, color = Muted)
        val repeatedBillMonths = data.gasappBills.groupingBy { it.month }.eachCount().filterValues { it > 1 }.keys
        if (repeatedBillMonths.isNotEmpty()) Text("같은 달의 청구가 여러 건 있어 모두 표시해요. 합계는 공급사 고지서에서 확인해 주세요.", style = MaterialTheme.typography.bodySmall, color = Muted)
        data.gasappBills.sortedByDescending { it.month }.forEach { bill ->
            Column(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("${bill.month.take(4)}.${bill.month.takeLast(2)} 청구", color = Muted, style = MaterialTheme.typography.labelMedium)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(bill.usage?.let { "${decimalText(it)} m³" } ?: "사용량 정보 없음", fontSize = 20.sp, fontWeight = FontWeight.Bold)
                    bill.amount?.let { Text("${decimalText(it, 0)}원", style = MaterialTheme.typography.bodyMedium) }
                }
                if (bill.start != null && bill.end != null) Text("${bill.start} ~ ${bill.end}", color = Muted, style = MaterialTheme.typography.bodySmall)
            }
            HorizontalDivider(color = Pale)
        }
        data.samchullyBills.sortedByDescending { it.billMonth }.forEach { bill ->
            Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                Text("${bill.billMonth.take(4)}.${bill.billMonth.takeLast(2)} 청구", color = Muted)
                bill.amount?.let { Text("${decimalText(it, 0)}원", fontWeight = FontWeight.Bold) }
                bill.reportedUsage?.let { Text("청구 사용량 ${decimalText(it)}") }
            }
            HorizontalDivider(color = Pale)
        }
        data.directBills.sortedByDescending { it.month }.forEach { bill ->
            Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                Text("${bill.month.replace('-', '.')} 청구", color = Muted)
                bill.usage?.let { Text("청구 사용량 ${decimalText(it)} m³") }
                bill.amount?.let { Text("${decimalText(it, 0)}원", fontWeight = FontWeight.Bold) }
                if (bill.start != null && bill.end != null) Text("${bill.start} ~ ${bill.end}", color = Muted)
            }
            HorizontalDivider(color = Pale)
        }
        data.energyTalkBills.sortedByDescending { it.month }.forEach { bill ->
            Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                Text("${bill.month.take(4)}.${bill.month.takeLast(2)} 청구", color = Muted)
                Text("사용량 ${bill.usage}")
                Text("청구금액 ${bill.amount}", fontWeight = FontWeight.Bold)
            }
            HorizontalDivider(color = Pale)
        }
        data.periods.sortedByDescending { it.end }.forEachIndexed { index, period ->
            Column(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("${period.start} ~ ${period.end}", color = Muted, style = MaterialTheme.typography.labelMedium)
                        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("${decimalText(period.usage)} m³", fontSize = 20.sp, fontWeight = FontWeight.Bold)
                            if (period.billMonth.isNotBlank()) Text("${period.billMonth.take(4)}.${period.billMonth.takeLast(2)} 청구", color = Muted, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    if (period.manual) IconButton(onClick = { edit(period) }) { Icon(Icons.Outlined.EditNote, "이 사용 이력 수정") }
                    IconButton(onClick = { delete(period) }) { Icon(Icons.Outlined.DeleteOutline, "이 사용 이력 삭제") }
                }
                if (period.previous != null && period.current != null) Text("누적 지침 ${decimalText(period.previous)} → ${decimalText(period.current)}", color = Muted, style = MaterialTheme.typography.bodySmall)
                if (period.amount != null) Text("청구 합계 ${decimalText(period.amount, 0)}원", color = Muted, style = MaterialTheme.typography.bodySmall)
            }
            if (index < data.periods.lastIndex) HorizontalDivider()
        }
        Text("실측 기록", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        if (data.observations.isEmpty()) EmptyNote("아직 실측 기록이 없어요", "검침 화면에서 계량기 숫자를 확인해 주세요.")
        data.observations.sortedByDescending { it.time }.take(40).forEach { observation ->
            SurfaceCard {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(dateOf(observation.time).toString(), style = MaterialTheme.typography.labelLarge, color = Muted)
                        Text("${decimalText(observation.reading)} m³", fontSize = 22.sp, fontWeight = FontWeight.Bold)
                    }
                    IconButton(onClick = { deleteObservation(observation) }) { Icon(Icons.Outlined.DeleteOutline, "이 실측 기록 삭제") }
                }
                observation.predicted?.let { predicted -> Text("확인 전 추정과 ${decimalText(observation.reading - predicted)} m³ 차이", style = MaterialTheme.typography.bodySmall, color = Muted) }
                if (observation.meter != data.profile.meter) Badge("이전 계량기")
            }
        }
    }
}

@Composable private fun SettingsPage(data: AppData, enable: () -> Unit, disable: () -> Unit, setTime: (Int, Int) -> Unit, setRepeatCount: (Int) -> Unit,
    login: () -> Unit, forget: () -> Unit, export: () -> Unit, restore: () -> Unit, meter: () -> Unit, erase: () -> Unit, update: () -> Unit, licenses: () -> Unit, open: (String) -> Unit, busy: Boolean, diagnostics: () -> Unit, energyLogin: () -> Unit) {
    var alphaLab by remember { mutableStateOf(false) }
    if (alphaLab) AlphaConnectionsDialog(data.profile.providerId, onDismiss = { alphaLab = false })
    val provider = Providers.get(data.profile.providerId)
    Page {
        Title("앱 설정")
        SettingsSection("보정알림") {
            SettingToggle("보정알림", "계량기 숫자를 확인할 시간을 알려드려요", Icons.Outlined.Notifications,
                data.profile.reminder) { if (it) enable() else disable() }
            val days = listOf("월요일", "화요일", "수요일", "목요일", "금요일", "토요일", "일요일")
            SettingChoice("요일", days[data.profile.reminderDay - 1], Icons.Outlined.CalendarToday, days) { setTime(days.indexOf(it) + 1, data.profile.reminderHour) }
            SettingChoice("시간", "${data.profile.reminderHour}시", Icons.Outlined.Schedule, (0..23).map { "${it}시" }) { setTime(data.profile.reminderDay, it.removeSuffix("시").toInt()) }
            SettingChoice("다음 날 다시 알림", "${data.profile.reminderRepeatCount}회", Icons.Outlined.Replay, (0..6).map { "${it}회" }) { setRepeatCount(it.removeSuffix("회").toInt()) }
            Text("보정을 깜빡하면 다음 날 같은 시각에 다시 알려드려요.", modifier = Modifier.padding(horizontal = 12.dp), color = Muted, style = MaterialTheme.typography.bodySmall)
            Text("한국 시간 기준이며 기기 상태에 따라 알림이 늦어질 수 있어요.", modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp), color = Muted, style = MaterialTheme.typography.bodySmall)
        }
        SettingsSection("공급사") {
            SettingInfo(provider.name, if (data.credentials == null && data.gasappConnection == null && data.energyTalkConnection == null) "저장된 로그인 정보 없음" else "연결 정보가 이 기기에 암호화되어 있어요", Icons.Outlined.Apartment)
            if ((provider.passwordConnection || provider.gasapp || provider.energyTalk) && data.profile.meter != "demo") SettingAction("다시 연결", Icons.Outlined.Login, login, "${provider.name} 계정과 계약을 다시 확인해요", !busy)
            if (provider.gasapp && provider.energyTalk && data.profile.meter != "demo") SettingAction("에너지톡으로 연결", Icons.Outlined.Login, energyLogin, "공식 로그인으로 주소를 연결해요", !busy)
            SettingAction(provider.websiteLabel, Icons.Outlined.OpenInNew, { open(provider.website) }, provider.name)
            if (data.credentials != null || data.gasappConnection != null || data.energyTalkConnection != null) SettingAction("로그인 정보 삭제", Icons.Outlined.NoAccounts, forget, "사용 기록은 그대로 유지해요", !busy)
        }
        SettingsSection("내 기록") {
            SettingAction("기록 내보내기", Icons.Outlined.FileUpload, export, "로그인 정보를 제외한 백업 파일을 만들어요")
            SettingAction("백업 가져오기", Icons.Outlined.FileDownload, restore, "현재 기록을 선택한 백업으로 바꿔요")
            SettingAction("새 계량기로 시작", Icons.Outlined.RestartAlt, meter, "이전 실측은 보관해요")
            SettingAction("모든 데이터 삭제", Icons.Outlined.DeleteOutline, erase, "로그인 정보와 기록을 모두 지워요", contentColor = MaterialTheme.colorScheme.error)
        }
        SettingsSection("도움말과 앱 정보") {
            SettingAction("공급사 추가 조회", Icons.Outlined.Search, { alphaLab = true }, "고객번호나 공식 로그인으로 요금을 확인해요", !busy)
            SettingAction("업데이트 확인", Icons.Outlined.SystemUpdate, update, "Google Play에서 최신 버전을 확인해요")
            SettingAction("테스터 그룹", Icons.Outlined.Groups, { open(AppLinks.TESTER_GROUP) }, "테스트 공지와 참여 계정을 관리해요")
            SettingAction("개인정보 처리방침", Icons.Outlined.PrivacyTip, { open(AppLinks.PRIVACY) })
            SettingAction("소스 코드", Icons.Outlined.Code, { open(AppLinks.SOURCE) }, "지원 범위와 개발 내용을 확인해요")
            SettingAction("오류 신고", Icons.Outlined.BugReport, { open(AppLinks.ISSUES) })
            SettingAction("진단 기록", Icons.Outlined.ListAlt, diagnostics, "오류 단계와 코드를 확인하고 복사해요. 자동 전송하지 않아요.")
            SettingAction("오픈소스 라이선스", Icons.Outlined.Policy, licenses)
        }
        Hint(Icons.Outlined.PrivacyTip, "계정 로그인, 청구 조회와 선택한 검침값 제출만 공급사에 직접 전송해요. 계산은 기기 안에서 이루어지며 광고와 사용자 추적 기능은 없어요.")
        Text("추정은 작년 계절 흐름과 최근 실측을 함께 사용해요. 외부 AI에 계정이나 생활 데이터를 보내지 않으며 정확도 범위를 보장하지 않아요.", color = Muted, style = MaterialTheme.typography.bodySmall)
        Text("똑똑 자가검침 AI  ${BuildConfig.VERSION_NAME}\n독립적으로 만든 비공식 앱이에요.", color = Muted, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable private fun SettingsSection(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(title, modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp), color = Teal, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Column(content = content)
    }
}
@Composable private fun SettingInfo(text: String, supportingText: String, icon: ImageVector) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(22.dp), tint = Muted)
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(text, fontWeight = FontWeight.SemiBold)
            Text(supportingText, color = Muted, style = MaterialTheme.typography.bodySmall)
        }
    }
}
@Composable private fun SettingToggle(text: String, supportingText: String, icon: ImageVector, checked: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(value = checked, role = Role.Switch, onValueChange = change).padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(22.dp), tint = Muted)
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(text, fontWeight = FontWeight.SemiBold)
            Text(supportingText, color = Muted, style = MaterialTheme.typography.bodySmall)
        }
        Switch(checked = checked, onCheckedChange = null)
    }
}
@Composable private fun SettingChoice(label: String, value: String, icon: ImageVector, values: List<String>, change: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick = { expanded = true }, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp), contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)) {
            Icon(icon, null, Modifier.size(22.dp), tint = Muted)
            Spacer(Modifier.width(16.dp))
            Text(label, Modifier.weight(1f), color = Ink)
            Text(value, color = Teal, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.width(8.dp))
            Icon(Icons.Outlined.ExpandMore, null, Modifier.size(20.dp))
        }
        SelectedOptionsMenu(expanded, { expanded = false }, value, values) { change(it); expanded = false }
    }
}
@Composable private fun SettingAction(text: String, icon: ImageVector, action: () -> Unit, supportingText: String? = null,
    enabled: Boolean = true, contentColor: Color = MaterialTheme.colorScheme.primary) {
    TextButton(onClick = action, enabled = enabled, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp), contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        colors = ButtonDefaults.textButtonColors(contentColor = contentColor)) {
        Icon(icon, null, Modifier.size(22.dp)); Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(text, color = if (enabled) contentColor else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f))
            if (supportingText != null) Text(supportingText, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
        Icon(Icons.Outlined.ChevronRight, null, Modifier.size(20.dp))
    }
}
@Composable private fun EmptyNote(title: String, text: String) {
    SurfaceCard { Icon(Icons.Outlined.Eco, null, tint = Teal, modifier = Modifier.size(36.dp)); Text(title, fontWeight = FontWeight.Bold); Text(text, color = Muted) }
}
@Composable private fun Choice(label: String, value: String, values: List<String>, change: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Column {
        Text(label, style = MaterialTheme.typography.labelLarge, color = Muted)
        Box {
            OutlinedButton(onClick = { expanded = true }, modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp), shape = RoundedCornerShape(12.dp)) {
                Text(value, Modifier.weight(1f)); Icon(Icons.Outlined.ExpandMore, null)
            }
            SelectedOptionsMenu(expanded, { expanded = false }, value, values) { change(it); expanded = false }
        }
    }
}

@Composable private fun SelectedOptionsMenu(expanded: Boolean, dismiss: () -> Unit, value: String, values: List<String>, change: (String) -> Unit) {
    val scroll = rememberScrollState()
    val itemPixels = with(LocalDensity.current) { 48.dp.roundToPx() }
    LaunchedEffect(expanded, scroll.maxValue, value, values) {
        if (expanded && scroll.maxValue != Int.MAX_VALUE) scroll.scrollTo((values.indexOf(value).coerceAtLeast(0) * itemPixels).coerceAtMost(scroll.maxValue))
    }
    DropdownMenu(expanded, onDismissRequest = dismiss, scrollState = scroll, modifier = Modifier.heightIn(max = 350.dp)) {
        values.forEach { item -> DropdownMenuItem(
            text = { Text(item, maxLines = 1) },
            modifier = Modifier.height(48.dp).semantics { selected = item == value },
            trailingIcon = { if (item == value) Icon(Icons.Outlined.Check, null) },
            onClick = { change(item) }) }
    }
}

@Composable private fun CalibrationDialog(initial: String, estimate: Estimate, busy: Boolean, close: () -> Unit, save: (String, (String?) -> Unit) -> Unit) {
    var value by rememberSaveable { mutableStateOf(initial.replace(",", "")) }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(onDismissRequest = { if (!busy) close() }, title = { Text("계량기를 보고 확인했나요?") },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text("지금 계량기의 누적 숫자와 맞춰 주세요. 확인한 값은 오늘의 실제 기록으로 저장해요.")
            OutlinedTextField(value, { value = it; error = null }, label = { Text("실제 계량기 숫자") }, suffix = { Text("m³") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), singleLine = true, modifier = Modifier.fillMaxWidth(), isError = error != null)
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(onClick = { runCatching { value = decimalText((number(value) - .1).coerceAtLeast(0.0)).replace(",", "") }.onFailure { error = "먼저 숫자를 입력해 주세요." } }, modifier = Modifier.weight(1f)) { Text("−0.1") }
                OutlinedButton(onClick = { runCatching { value = decimalText(number(value) + .1).replace(",", "") }.onFailure { error = "먼저 숫자를 입력해 주세요." } }, modifier = Modifier.weight(1f)) { Text("+0.1") }
            }
            if (estimate.reading != null) Text("확인 전 추정 ${decimalText(estimate.reading)} m³", color = Muted, style = MaterialTheme.typography.bodySmall)
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            Text("여기서는 실측값만 저장해요. 공급사 입력은 제출 탭에서 값과 기간을 다시 확인한 뒤 진행합니다.", style = MaterialTheme.typography.bodySmall, color = Muted)
        } },
        confirmButton = { TextButton(onClick = { save(value) { error = it } }, enabled = !busy) { Text("이 숫자로 확인") } },
        dismissButton = { TextButton(onClick = close, enabled = !busy) { Text("나중에") } })
}

@Composable private fun HistoryDialog(busy: Boolean, editing: UsagePeriod? = null, close: () -> Unit, save: (String, String, String, (String?) -> Unit) -> Unit) {
    val month = YearMonth.from(today()).minusYears(1)
    var start by rememberSaveable(editing) { mutableStateOf(editing?.start ?: month.atDay(1).toString()) }
    var end by rememberSaveable(editing) { mutableStateOf(editing?.end ?: month.atEndOfMonth().toString()) }
    var usage by rememberSaveable(editing) { mutableStateOf(editing?.let { decimalText(it.usage).replace(",", "") } ?: "") }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(onDismissRequest = { if (!busy) close() }, title = { Text(if (editing != null) "사용 이력 수정" else "과거 사용량 추가") },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("청구서의 사용 기간과 보정 전 사용량(m³)을 입력해 주세요. 지침이 있다면 당월 지침에서 전월 지침을 빼면 돼요.")
            OutlinedTextField(start, { start = it }, label = { Text("사용 시작일 YYYY-MM-DD") }, singleLine = true)
            OutlinedTextField(end, { end = it }, label = { Text("사용 종료일 YYYY-MM-DD") }, singleLine = true)
            OutlinedTextField(usage, { usage = it }, label = { Text("기간 사용량") }, suffix = { Text("m³") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
            Text("달 전체 사용량만 알고 있다면 해당 월 1일부터 마지막 날까지 입력해 주세요.", color = Muted, style = MaterialTheme.typography.bodySmall)
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        } }, confirmButton = { TextButton(onClick = { save(start, end, usage) { error = it } }, enabled = !busy) { Text("저장") } },
        dismissButton = { TextButton(onClick = close, enabled = !busy) { Text("취소") } })
}

@Composable private fun LoginDialog(provider: Provider, busy: Boolean, progress: String, progressCurrent: Int, progressTotal: Int, contracts: List<Contract>, error: String?, close: () -> Unit,
    login: (String, String, Boolean) -> Unit, choose: (Contract) -> Unit, open: (String) -> Unit, diagnostics: () -> Unit) {
    var username by rememberSaveable { mutableStateOf("") }
    // Deliberately not saveable: a password or its visibility must never reach a state bundle.
    var password by remember { mutableStateOf("") }
    var visible by remember { mutableStateOf(false) }
    var rememberPassword by rememberSaveable { mutableStateOf(true) }
    AlertDialog(onDismissRequest = { if (!busy) close() }, title = { Text(if (contracts.size > 1) "사용 계약을 선택해 주세요" else "${provider.name} 연결") },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (contracts.size > 1) contracts.forEach { contract -> OutlinedButton(onClick = { choose(contract) }, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text(contract.label) } }
            else {
                Text("${provider.name} 홈페이지 계정으로 로그인해요. 기기에서 공급사로 직접 연결해 청구 이력과 검침 기간을 확인하고, 동의한 경우 검침값도 입력할 수 있어요.")
                OutlinedTextField(username, { username = it }, label = { Text("아이디") }, singleLine = true, enabled = !busy)
                OutlinedTextField(password, { password = it }, label = { Text("비밀번호") }, singleLine = true, enabled = !busy,
                    visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    trailingIcon = { IconButton(onClick = { visible = !visible }) { Icon(if (visible) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility, if (visible) "비밀번호 숨기기" else "비밀번호 보기") } })
                Row(Modifier.fillMaxWidth().toggleable(value = rememberPassword, enabled = !busy, role = Role.Checkbox, onValueChange = { rememberPassword = it }), verticalAlignment = Alignment.CenterVertically) { Checkbox(rememberPassword, null, enabled = !busy); Text("이 기기에 암호화해서 저장", style = MaterialTheme.typography.bodySmall) }
                TextButton(onClick = { open(provider.accountRecovery) }, enabled = !busy) { Text("아이디·비밀번호가 기억나지 않아요") }
                if (provider.skens) TextButton(onClick = { open(provider.registration) }, enabled = !busy) { Text("${provider.name} 회원가입") }
                if (busy) {
                    if (progressTotal > 0) LinearProgressIndicator(progress = { (progressCurrent.toFloat() / progressTotal).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                    else LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text(progress.ifBlank { "공급사 정보를 확인하는 중" }, color = Muted, style = MaterialTheme.typography.bodySmall)
                }
                if (!busy && error != null) Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = diagnostics, enabled = !busy) { Text("진단 기록") }
            }
        } }, confirmButton = { if (contracts.size <= 1) TextButton(onClick = { login(username, password, rememberPassword) }, enabled = !busy && username.isNotBlank() && password.isNotBlank()) { Text("로그인하고 조회") } },
        dismissButton = { TextButton(onClick = close, enabled = !busy) { Text("취소") } })
}
