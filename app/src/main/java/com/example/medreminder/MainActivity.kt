package com.example.medreminder

import android.Manifest
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.speech.RecognizerIntent
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.FileProvider
import com.example.medreminder.ui.theme.MedReminderTheme
import com.example.medreminder.ui.theme.statusColors
import kotlinx.coroutines.delay
import java.io.File
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

enum class Screen { HOME, MEDICINES, ADD, HISTORY, SETTINGS }

private const val MAX_NAME = 40
private const val MAX_NOTE = 60
private const val MAX_COURSE_DAYS = 3650 // about 10 years

class MainActivity : ComponentActivity() {

    private val doses = mutableStateListOf<Dose>()
    private val history = mutableStateListOf<HistoryEntry>()
    private var canExact by mutableStateOf(true)
    private var notificationsOn by mutableStateOf(true)
    private var hideOnLock by mutableStateOf(true)
    private var requirePhoto by mutableStateOf(true)
    private var parentReport by mutableStateOf(false)
    private var parentPhone by mutableStateOf("")
    private var smsAllowed by mutableStateOf(false)
    private var userName by mutableStateOf("")
    private var snoozeMinutes by mutableIntStateOf(10)

    // Text heard for the Add screen (consumed by the Add screen)
    private var voiceText by mutableStateOf<String?>(null)

    // true = the microphone was opened from Home to say "Taken"
    private var voiceForTaken = false

    // The photo that is being taken right now (kept safe if the phone closes the app)
    private var pendingPhotoDoseId = -1
    private var pendingPhotoPath: String? = null

    // A dose whose camera must be opened (set by the notification's "Taken (photo)" button)
    private var photoRequestId = -1

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            notificationsOn = NotificationManagerCompat.from(this).areNotificationsEnabled()
        }

    /** Permission to send the SMS reports. */
    private val smsPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            smsAllowed = granted
            if (!granted && parentReport) {
                parentReport = false
                setParentReport(this, false)
                toast("SMS was not allowed, so the parent report is off.")
            }
        }

    private val speechLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK) {
                val spoken = result.data
                    ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                    ?.firstOrNull()
                if (spoken != null) {
                    if (voiceForTaken) handleCommandVoice(spoken) else voiceText = spoken
                }
            }
        }

    /** Called when the camera closes. saved = true only if a photo was really taken. */
    private val takePicture =
        registerForActivityResult(ActivityResultContracts.TakePicture()) { saved ->
            val path = pendingPhotoPath
            val id = pendingPhotoDoseId
            pendingPhotoPath = null
            pendingPhotoDoseId = -1

            val file = path?.let { File(it) }
            if (!saved || file == null || !file.exists() || file.length() == 0L) {
                file?.delete()
                toast("No photo was taken, so the dose was not marked as Taken.")
                return@registerForActivityResult
            }

            val dose = DoseStore.find(this, id)
            if (dose == null || dose.status != Status.DUE) {
                file.delete()
                toast("This dose was already marked or missed.")
                return@registerForActivityResult
            }

            shrinkPhoto(file.absolutePath) // keep the file small
            if (applyStatus(dose, Status.TAKEN, file.absolutePath)) {
                toast("Photo saved. ${dose.name} marked as Taken.")
            } else {
                file.delete() // too late: the 30 minutes were over
            }
        }

    private fun toast(message: String) =
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()

    /** Why "Taken" is not possible right now. */
    private fun windowMessage(dose: Dose): String = when {
        dose.status != Status.DUE -> "This dose was already marked or missed."
        dose.minutesPastDue() < 0 -> "Taken opens at ${dose.timeText}."
        else -> "Too late. Taken was only open until ${dose.takenUntilText}."
    }

    /** Opens the camera. When a photo is taken the dose is marked as Taken. */
    private fun startPhotoTaken(dose: Dose) {
        if (!dose.isTakenWindowOpen) {
            toast(windowMessage(dose))
            return
        }
        try {
            val dir = File(filesDir, "photos").apply { mkdirs() }
            val file = File(dir, "dose_${dose.id}_${System.currentTimeMillis()}.jpg")
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            pendingPhotoDoseId = dose.id
            pendingPhotoPath = file.absolutePath
            takePicture.launch(uri)
        } catch (e: Exception) {
            pendingPhotoDoseId = -1
            pendingPhotoPath = null
            toast(
                "The camera is not available. If your phone has no camera, " +
                        "turn off \"Require a photo\" in Settings."
            )
        }
    }

    private fun startVoice(forTaken: Boolean) {
        voiceForTaken = forTaken
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-US")
            // Works without internet when the English offline speech pack is downloaded
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(
                RecognizerIntent.EXTRA_PROMPT,
                if (forTaken) "Say: I took Panadol" else "Say: Panadol 500 mg twice a day"
            )
        }
        try {
            speechLauncher.launch(intent)
        } catch (e: Exception) {
            toast("Voice input is not available on this phone. Install or update the Google app.")
        }
    }

    /** Understands "I took Panadol", "Taken", "Skip Panadol". */
    private fun handleCommandVoice(spoken: String) {
        val s = spoken.lowercase()

        val status = when {
            Regex("\\b(skip|skipped|skipping)\\b").containsMatchIn(s) -> Status.SKIPPED
            Regex("\\b(taken|took|take|taking|had|done|finished)\\b").containsMatchIn(s) ->
                Status.TAKEN
            else -> null
        }
        if (status == null) {
            toast("Heard: \"$spoken\". Say for example: \"I took Panadol\" or \"Taken\".")
            return
        }

        val today = LocalDate.now()
        val pending = doses
            .filter { it.isScheduledOn(today) && it.status == Status.DUE }
            .sortedBy { it.hour * 60 + it.minute }
        if (pending.isEmpty()) {
            toast("No pending dose to mark today.")
            return
        }

        // Taken only works inside the 30 minute window, Skip works any time
        val candidates =
            if (status == Status.TAKEN) pending.filter { it.isTakenWindowOpen } else pending
        if (candidates.isEmpty()) {
            toast(
                "Taken only works for $TAKEN_WINDOW_MIN minutes from the dose time. " +
                        windowMessage(pending.first())
            )
            return
        }

        // 1) A medicine name was spoken
        val byName = candidates.filter { d ->
            val base = splitName(d.name).first.lowercase().trim()
            base.isNotEmpty() && s.contains(base)
        }

        val target: Dose = if (byName.isNotEmpty()) {
            byName.first()
        } else {
            // 2) No name matched: only accept if nothing else was said
            val leftover = s.split(Regex("[^a-z0-9']+"))
                .filter { it.isNotBlank() && it !in FILLER_WORDS && !it.all(Char::isDigit) }
            if (leftover.isNotEmpty()) {
                toast("No pending dose found for \"${leftover.joinToString(" ")}\".")
                return
            }
            candidates.first()
        }

        // A photo is required for Taken, so open the camera instead
        if (status == Status.TAKEN && requirePhoto) {
            toast("Take a photo of ${target.name} to mark it as Taken.")
            startPhotoTaken(target)
            return
        }

        if (applyStatus(target, status, "")) {
            toast(
                "${target.name}: marked as " +
                        (if (status == Status.TAKEN) "Taken" else "Skipped")
            )
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // If the phone closed the app while the camera was open, remember the photo
        pendingPhotoDoseId = savedInstanceState?.getInt("photo_dose", -1) ?: -1
        pendingPhotoPath = savedInstanceState?.getString("photo_path")

        // Opened from the notification's "Taken (photo)" button
        if (savedInstanceState == null) {
            photoRequestId = intent.getIntExtra(EXTRA_PHOTO_DOSE, -1)
        }

        // The app is always light (white), so keep the status bar icons dark
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
        )

        Notifier.createChannel(this)
        if (Build.VERSION.SDK_INT >= 33) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        requirePhoto = getRequirePhoto(this)

        // Load data before the first screen is drawn (needed after screen rotation)
        reload()

        setContent {
            MedReminderTheme {
                var screen by rememberSaveable { mutableStateOf(Screen.HOME) }
                // The medicine being edited is identified by its group id
                var editingGroup by rememberSaveable { mutableStateOf<Int?>(null) }
                val editing: List<Dose>? = editingGroup?.let { g ->
                    doses.filter { it.group == g }
                        .sortedBy { it.hour * 60 + it.minute }
                        .takeIf { it.isNotEmpty() }
                }

                // Every 20 seconds: a dose not taken within 30 minutes becomes "missed"
                LaunchedEffect(Unit) {
                    while (true) {
                        delay(20_000)
                        reload()
                    }
                }

                BackHandler(enabled = screen != Screen.HOME) {
                    editingGroup = null
                    screen = Screen.HOME
                }

                val tabs = listOf(
                    Triple(Screen.HOME, "Home", Icons.Default.Home),
                    Triple(Screen.MEDICINES, "Medicines", Icons.AutoMirrored.Filled.List),
                    Triple(Screen.ADD, "Add", Icons.Default.Add),
                    Triple(Screen.HISTORY, "History", Icons.Default.DateRange),
                    Triple(Screen.SETTINGS, "Settings", Icons.Default.Settings)
                )

                Scaffold(
                    modifier = Modifier.fillMaxSize(),
                    bottomBar = {
                        NavigationBar {
                            tabs.forEach { (target, label, icon) ->
                                NavigationBarItem(
                                    selected = screen == target,
                                    onClick = {
                                        if (target == Screen.ADD) editingGroup = null
                                        screen = target
                                    },
                                    icon = { Icon(icon, contentDescription = null) },
                                    label = { Text(label) }
                                )
                            }
                        }
                    }
                ) { padding ->
                    when (screen) {
                        Screen.HOME -> HomeScreen(
                            userName = userName,
                            doses = doses,
                            canExact = canExact,
                            notificationsOn = notificationsOn,
                            requirePhoto = requirePhoto,
                            onAllowExact = ::openExactAlarmSettings,
                            onOpenNotificationSettings = ::openNotificationSettings,
                            onStatus = ::updateStatus,
                            onVoiceTaken = { startVoice(true) },
                            onPhotoTaken = ::startPhotoTaken,
                            modifier = Modifier.padding(padding)
                        )

                        Screen.MEDICINES -> MedicinesScreen(
                            doses = doses,
                            onEdit = { group ->
                                editingGroup = group
                                screen = Screen.ADD
                            },
                            onDelete = ::deleteMedicine,
                            onAddClick = {
                                editingGroup = null
                                screen = Screen.ADD
                            },
                            modifier = Modifier.padding(padding)
                        )

                        Screen.ADD -> key(editingGroup) {
                            AddMedicineScreen(
                                initial = editing,
                                voiceText = voiceText,
                                onMic = { startVoice(false) },
                                onVoiceUsed = { voiceText = null },
                                onSave = { input ->
                                    saveMedicine(editingGroup, input)
                                    editingGroup = null
                                    screen = Screen.MEDICINES
                                },
                                modifier = Modifier.padding(padding)
                            )
                        }

                        Screen.HISTORY -> HistoryScreen(
                            history = history,
                            doses = doses,
                            onClear = ::clearHistory,
                            modifier = Modifier.padding(padding)
                        )

                        Screen.SETTINGS -> SettingsScreen(
                            name = userName,
                            snooze = snoozeMinutes,
                            hideOnLock = hideOnLock,
                            requirePhoto = requirePhoto,
                            parentReport = parentReport,
                            parentPhone = parentPhone,
                            smsAllowed = smsAllowed,
                            onNameChange = {
                                userName = it
                                DoseStore.setName(this@MainActivity, it)
                            },
                            onSnoozeChange = {
                                snoozeMinutes = it
                                DoseStore.setSnooze(this@MainActivity, it)
                            },
                            onHideOnLockChange = {
                                hideOnLock = it
                                setHideOnLock(this@MainActivity, it)
                            },
                            onRequirePhotoChange = {
                                requirePhoto = it
                                setRequirePhoto(this@MainActivity, it)
                            },
                            onParentReportChange = ::changeParentReport,
                            onParentPhoneChange = {
                                parentPhone = it
                                setParentPhone(this@MainActivity, it)
                            },
                            onTestReport = ::sendTestReport,
                            modifier = Modifier.padding(padding)
                        )
                    }
                }
            }
        }
    }

    /** The app is already open and the notification's "Taken (photo)" button was pressed. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        photoRequestId = intent.getIntExtra(EXTRA_PHOTO_DOSE, -1)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt("photo_dose", pendingPhotoDoseId)
        outState.putString("photo_path", pendingPhotoPath)
    }

    override fun onResume() {
        super.onResume()
        userName = DoseStore.getName(this)
        snoozeMinutes = DoseStore.getSnooze(this)
        hideOnLock = getHideOnLock(this)
        requirePhoto = getRequirePhoto(this)
        parentReport = getParentReport(this)
        parentPhone = getParentPhone(this)
        smsAllowed = ParentReport.canSend(this)
        notificationsOn = NotificationManagerCompat.from(this).areNotificationsEnabled()
        reload() // picks up changes made from the notification buttons
        canExact = ReminderScheduler.canExact(this)
        ReminderScheduler.scheduleAll(this, doses)

        // Start the camera that was asked for by the notification
        if (photoRequestId != -1) {
            val id = photoRequestId
            photoRequestId = -1
            intent.removeExtra(EXTRA_PHOTO_DOSE)

            val dose = doses.firstOrNull { it.id == id }
            if (dose != null && dose.status == Status.DUE) startPhotoTaken(dose)
            else toast("This dose was already marked or missed.")
        }
    }

    private fun reload() {
        // Loading also marks late doses as missed and tells the parent
        val list = DoseStore.load(this).sortedBy { it.hour * 60 + it.minute }
        doses.clear()
        doses.addAll(list)
        history.clear()
        history.addAll(DoseStore.loadHistory(this))
    }

    /** group == null means a new medicine, otherwise the whole medicine is updated. */
    private fun saveMedicine(group: Int?, input: MedicineInput) {
        if (group == null) {
            DoseStore.add(this, input)
                .forEach { ReminderScheduler.schedule(this, it) }
        } else {
            // Cancel the old alarms, then schedule the updated ones
            doses.filter { it.group == group }.forEach {
                ReminderScheduler.cancel(this, it.id)
                Notifier.dismiss(this, it.id)
            }
            val (updated, _) = DoseStore.updateGroup(this, group, input)
            updated.forEach { ReminderScheduler.schedule(this, it) }
        }
        reload()
    }

    private fun updateStatus(dose: Dose, status: Status) {
        applyStatus(dose, status, "")
    }

    /** photo = path of the proof photo ("" when there is none). Returns true if it worked. */
    private fun applyStatus(dose: Dose, status: Status, photo: String): Boolean {
        val ok = DoseStore.setStatus(this, dose.id, status, photo)
        if (ok) {
            ReminderScheduler.cancelFollowUps(this, dose.id) // stop the remaining rings
            Notifier.dismiss(this, dose.id)
        } else {
            toast(windowMessage(dose))
        }
        reload()
        return ok
    }

    private fun deleteMedicine(group: Int) {
        DoseStore.deleteGroup(this, group).forEach {
            ReminderScheduler.cancel(this, it)
            Notifier.dismiss(this, it)
        }
        reload()
    }

    private fun clearHistory() {
        DoseStore.clearHistory(this)
        reload()
    }

    /** Turns the parent report on or off. */
    private fun changeParentReport(enabled: Boolean) {
        if (enabled && getParentPhone(this).length < 7) {
            toast("Enter the parent's phone number first.")
            return
        }
        parentReport = enabled
        setParentReport(this, enabled)
        if (enabled && !ParentReport.canSend(this)) {
            smsPermission.launch(Manifest.permission.SEND_SMS)
        }
    }

    private fun sendTestReport() {
        if (parentPhone.length < 7) {
            toast("Enter the parent's phone number first.")
            return
        }
        if (!ParentReport.canSend(this)) {
            smsPermission.launch(Manifest.permission.SEND_SMS)
            toast("Allow SMS, then press the test button again.")
            return
        }
        toast(
            if (ParentReport.sendTest(this)) "Test message sent to $parentPhone."
            else "The message could not be sent. Check the number, the SIM and the signal."
        )
    }

    private fun openExactAlarmSettings() {
        if (Build.VERSION.SDK_INT >= 31) {
            startActivity(
                Intent(
                    Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                    Uri.parse("package:$packageName")
                )
            )
        }
    }

    private fun openNotificationSettings() {
        startActivity(
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
        )
    }
}

private fun stockLabel(d: Dose) = if (d.stock == 0) "finished" else "${d.stock} left"

/* ------------------------------ PHOTOS ------------------------------ */

/**
 * Loads a photo from a file. The longest side ends up between maxSide and 2 x maxSide,
 * and the photo is turned upright if the camera saved it sideways.
 */
private fun loadPhoto(path: String, maxSide: Int): Bitmap? {
    return try {
        if (!File(path).exists()) return null

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        val longest = maxOf(bounds.outWidth, bounds.outHeight)
        var sample = 1
        while (longest / (sample * 2) >= maxSide) sample *= 2

        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        val bitmap = BitmapFactory.decodeFile(path, options) ?: return null

        val degrees = when (
            ExifInterface(path).getAttributeInt(
                ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL
            )
        ) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> 0f
        }

        if (degrees == 0f) bitmap
        else Bitmap.createBitmap(
            bitmap, 0, 0, bitmap.width, bitmap.height,
            Matrix().apply { postRotate(degrees) }, true
        )
    } catch (e: Exception) {
        null
    }
}

/** Makes the saved photo smaller so it does not fill the phone's storage. */
private fun shrinkPhoto(path: String) {
    val bitmap = loadPhoto(path, 1024) ?: return
    try {
        File(path).outputStream().use { out ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, 75, out)
        }
    } catch (e: Exception) {
        // Keep the original photo if it cannot be shrunk
    }
}

@Composable
fun PhotoThumb(path: String, onClick: () -> Unit) {
    val bitmap = remember(path) { loadPhoto(path, 120) }
    if (bitmap != null) {
        Image(
            bitmap = bitmap.asImageBitmap(),
            contentDescription = "Photo taken with this dose",
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .size(44.dp)
                .clip(RoundedCornerShape(8.dp))
                .clickable(onClick = onClick)
        )
    }
}

/** Words ignored when working out which medicine was named in "I took ...". */
private val FILLER_WORDS = setOf(
    "i", "ive", "i've", "have", "had", "my", "the", "a", "an", "medicine", "medication",
    "tablet", "tablets", "pill", "pills", "dose", "just", "please", "now", "already",
    "it", "taken", "took", "take", "taking", "skip", "skipped", "skipping", "done",
    "finished", "mark", "as", "that", "this", "next", "is", "was", "been", "has",
    "today", "to", "for", "and", "mg", "ml"
)

/** Current time in minutes since midnight. It refreshes by itself every 15 seconds. */
@Composable
fun rememberNowMinutes(): Int {
    var now by remember {
        mutableIntStateOf(LocalTime.now().let { it.hour * 60 + it.minute })
    }
    LaunchedEffect(Unit) {
        while (true) {
            delay(15_000)
            now = LocalTime.now().let { it.hour * 60 + it.minute }
        }
    }
    return now
}

/* ------------------------------ HOME ------------------------------ */

@Composable
fun HomeScreen(
    userName: String,
    doses: List<Dose>,
    canExact: Boolean,
    notificationsOn: Boolean,
    requirePhoto: Boolean,
    onAllowExact: () -> Unit,
    onOpenNotificationSettings: () -> Unit,
    onStatus: (Dose, Status) -> Unit,
    onVoiceTaken: () -> Unit,
    onPhotoTaken: (Dose) -> Unit,
    modifier: Modifier = Modifier
) {
    val today = LocalDate.now()
    val nowMinutes = rememberNowMinutes()

    val todayDoses = doses.filter { it.isScheduledOn(today) }
    val next = todayDoses.firstOrNull { it.status == Status.DUE }
    val taken = todayDoses.count { it.status == Status.TAKEN }
    val lowStock = doses.filter { it.isLowStock && !it.isCourseFinished }
        .distinctBy { it.group }

    val greeting = when (LocalTime.now().hour) {
        in 5..11 -> "Good morning"
        in 12..16 -> "Good afternoon"
        in 17..20 -> "Good evening"
        else -> "Good night"
    }
    val title = if (userName.isBlank()) greeting else "$greeting, ${userName.trim()}"
    val dateText = today.format(DateTimeFormatter.ofPattern("EEEE, d MMMM"))

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Column {
                Text(
                    text = dateText,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = title,
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        if (!notificationsOn) {
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer
                    )
                ) {
                    Column(Modifier.padding(12.dp)) {
                        Text(
                            "Notifications are turned off",
                            fontWeight = FontWeight.Bold
                        )
                        Text("You will not get medicine reminders until you turn them on.")
                        TextButton(onClick = onOpenNotificationSettings) {
                            Text("Open settings")
                        }
                    }
                }
            }
        }

        if (!canExact) {
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer
                    )
                ) {
                    Column(Modifier.padding(12.dp)) {
                        Text("Allow exact alarms so reminders ring on time.")
                        TextButton(onClick = onAllowExact) { Text("Allow") }
                    }
                }
            }
        }

        if (lowStock.isNotEmpty()) {
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.tertiaryContainer
                    )
                ) {
                    Column(Modifier.padding(12.dp)) {
                        Text("Refill soon", fontWeight = FontWeight.Bold)
                        lowStock.forEach {
                            Text(
                                "${it.name} – ${stockLabel(it)}",
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }

        if (todayDoses.isNotEmpty()) {
            item {
                Column {
                    Text(
                        text = "$taken of ${todayDoses.size} taken today",
                        style = MaterialTheme.typography.labelLarge
                    )
                    Spacer(Modifier.height(6.dp))
                    LinearProgressIndicator(
                        progress = { taken.toFloat() / todayDoses.size },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }

        item {
            if (next != null) {
                val minutesPast = nowMinutes - (next.hour * 60 + next.minute)
                val due = minutesPast >= 0
                val overdue = minutesPast >= OVERDUE_AFTER_MIN
                // Taken works only from the dose time until TAKEN_WINDOW_MIN minutes later
                val takenOpen = minutesPast in 0 until TAKEN_WINDOW_MIN

                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer
                    )
                ) {
                    Column(Modifier.padding(16.dp)) {
                        Text(
                            text = when {
                                overdue -> "OVERDUE"
                                due -> "DUE NOW"
                                else -> "NEXT DOSE"
                            },
                            style = MaterialTheme.typography.labelLarge,
                            color = if (overdue) MaterialTheme.colorScheme.error
                            else MaterialTheme.colorScheme.primary
                        )
                        Spacer(Modifier.height(8.dp))
                        Text(
                            next.name,
                            fontSize = 20.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(next.timeText)
                        if (next.note.isNotBlank()) {
                            Text(
                                "Note: ${next.note}",
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Spacer(Modifier.height(16.dp))

                        if (requirePhoto) {
                            // Taken only works with a photo from the camera
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    onClick = { onPhotoTaken(next) },
                                    enabled = takenOpen,
                                    modifier = Modifier.weight(1f)
                                ) { Text("📷  Taken") }
                                OutlinedButton(
                                    onClick = { onStatus(next, Status.SKIPPED) },
                                    modifier = Modifier.weight(1f)
                                ) { Text("Skip") }
                            }
                        } else {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    onClick = { onStatus(next, Status.TAKEN) },
                                    enabled = takenOpen,
                                    modifier = Modifier.weight(1f)
                                ) { Text("Taken") }
                                OutlinedButton(
                                    onClick = { onStatus(next, Status.SKIPPED) },
                                    modifier = Modifier.weight(1f)
                                ) { Text("Skip") }
                            }
                            Spacer(Modifier.height(8.dp))
                            FilledTonalButton(
                                onClick = { onPhotoTaken(next) },
                                enabled = takenOpen,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("📷  Take photo & mark Taken")
                            }
                        }

                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = when {
                                minutesPast < 0 -> "Taken opens at ${next.timeText}."
                                takenOpen ->
                                    "Taken is open until ${next.takenUntilText} " +
                                            "(${TAKEN_WINDOW_MIN - minutesPast} min left)."
                                else -> "The $TAKEN_WINDOW_MIN minutes are over."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        Spacer(Modifier.height(8.dp))
                        FilledTonalButton(
                            onClick = onVoiceTaken,
                            enabled = takenOpen,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("🎤  Say \"Taken\"")
                        }
                    }
                }
            } else {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.secondaryContainer
                    )
                ) {
                    Text(
                        text = when {
                            doses.isEmpty() -> "No medicines yet. Open the Add tab."
                            todayDoses.isEmpty() -> "Nothing scheduled today."
                            else -> "All done for today!"
                        },
                        modifier = Modifier.padding(16.dp),
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }
        }

        item {
            Text("Today's schedule", fontSize = 18.sp, fontWeight = FontWeight.Bold)
        }

        items(items = todayDoses, key = { it.id }) { dose ->
            DoseRow(dose, nowMinutes)
            HorizontalDivider()
        }
    }
}

@Composable
fun DoseRow(dose: Dose, nowMinutes: Int) {
    val colors = statusColors()
    val minutesPast = nowMinutes - (dose.hour * 60 + dose.minute)
    val overdue = dose.status == Status.DUE && minutesPast >= OVERDUE_AFTER_MIN
    val dueNow = dose.status == Status.DUE && minutesPast in 0 until OVERDUE_AFTER_MIN

    val (symbol, label, color) = when {
        dose.status == Status.TAKEN -> Triple("✓", "Taken", colors.taken)
        dose.status == Status.SKIPPED -> Triple("–", "Skipped", colors.skipped)
        dose.status == Status.MISSED -> Triple("✕", "Missed", colors.missed)
        overdue -> Triple("!", "Overdue", colors.missed)
        dueNow -> Triple("●", "Due now", colors.due)
        else -> Triple("•", "Upcoming", colors.due)
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(text = symbol, color = color, fontSize = 22.sp)

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = dose.name,
                fontWeight = FontWeight.Medium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = dose.timeText,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        Text(text = label, color = color, style = MaterialTheme.typography.labelMedium)
    }
}

/* --------------------------- MEDICINES LIST --------------------------- */

@Composable
fun MedicinesScreen(
    doses: List<Dose>,
    onEdit: (group: Int) -> Unit,
    onDelete: (group: Int) -> Unit,
    onAddClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    // One card per medicine: all doses with the same group are shown together.
    // Medicines whose course has finished go to the bottom.
    val medicines: List<List<Dose>> = doses
        .groupBy { it.group }
        .values
        .map { g -> g.sortedBy { it.hour * 60 + it.minute } }
        .sortedWith(
            compareBy<List<Dose>>(
                { it.first().isCourseFinished },
                { it.first().hour * 60 + it.first().minute }
            )
        )

    var toDelete by remember { mutableStateOf<List<Dose>?>(null) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(16.dp)
    ) {
        Text("My medicines", fontSize = 22.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(4.dp))
        Text(
            text = "${medicines.size} added",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(16.dp))

        if (medicines.isEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Text("No medicines added yet", fontSize = 18.sp)
                Spacer(Modifier.height(12.dp))
                Button(onClick = onAddClick) { Text("Add medicine") }
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                items(items = medicines, key = { it.first().group }) { group ->
                    val first = group.first()
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceVariant
                        )
                    ) {
                        Row(
                            modifier = Modifier.padding(
                                start = 16.dp, top = 8.dp, bottom = 8.dp, end = 4.dp
                            ),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    first.name,
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 16.sp,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = first.daysText,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Text(
                                    text = group.joinToString(" · ") { it.timeText },
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                if (first.note.isNotBlank()) {
                                    Text(
                                        text = "Note: ${first.note}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                val course = first.courseText
                                if (course.isNotEmpty()) {
                                    Text(
                                        text = course,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (first.isCourseFinished)
                                            MaterialTheme.colorScheme.error
                                        else MaterialTheme.colorScheme.primary
                                    )
                                }
                                if (first.stock >= 0) {
                                    val text = stockLabel(first) +
                                            (if (first.isLowStock) " · refill soon" else "")
                                    Text(
                                        text = text,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (first.isLowStock) MaterialTheme.colorScheme.error
                                        else MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                            IconButton(onClick = { onEdit(first.group) }) {
                                Icon(Icons.Default.Edit, contentDescription = "Edit ${first.name}")
                            }
                            IconButton(onClick = { toDelete = group }) {
                                Icon(
                                    Icons.Default.Delete,
                                    contentDescription = "Delete ${first.name}"
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    toDelete?.let { group ->
        val first = group.first()
        AlertDialog(
            onDismissRequest = { toDelete = null },
            title = { Text("Delete medicine?") },
            text = {
                Text(
                    "${first.name} and its ${group.size} " +
                            (if (group.size == 1) "reminder" else "reminders") +
                            " will be removed.",
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    onDelete(first.group)
                    toDelete = null
                }) { Text("Delete") }
            },
            dismissButton = {
                TextButton(onClick = { toDelete = null }) { Text("Cancel") }
            }
        )
    }
}

/* ---------------------------- ADD / EDIT ---------------------------- */

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DayChip(label: String, selected: Boolean, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = if (selected) MaterialTheme.colorScheme.primary
        else MaterialTheme.colorScheme.surfaceVariant,
        contentColor = if (selected) MaterialTheme.colorScheme.onPrimary
        else MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.size(40.dp)
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(label, fontWeight = FontWeight.Medium)
        }
    }
}

private val UNITS = listOf(
    "mg", "ml", "g", "mcg", "IU", "drops", "tsp", "puff(s)", "tablet(s)", "capsule(s)"
)

private val NOTE_SUGGESTIONS = listOf(
    "After food", "Before food", "Empty stomach", "Before sleep"
)

/** Course length choices: number of days (0 = ongoing) and its label. */
private val COURSE_CHIPS = listOf(
    0 to "Ongoing",
    3 to "3 days",
    5 to "5 days",
    7 to "7 days",
    10 to "10 days",
    14 to "14 days",
    30 to "1 month",
    60 to "2 months",
    90 to "3 months",
    180 to "6 months",
    365 to "1 year"
)

private val DOSE_REGEX = Regex(
    "^(.*) (\\d+(?:\\.\\d+)?) (" + UNITS.joinToString("|") { Regex.escape(it) } + ")$"
)

/** Splits "Panadol 500 mg" into (name, amount, unit). */
private fun splitName(full: String): Triple<String, String, String> {
    val m = DOSE_REGEX.matchEntire(full)
    return if (m != null) Triple(m.groupValues[1], m.groupValues[2], m.groupValues[3])
    else Triple(full, "", "mg")
}

/* ----------------------------- VOICE INPUT ----------------------------- */

private data class VoiceResult(
    val name: String,
    val amount: String,
    val unit: String?,
    val timesPerDay: Int?
)

private fun unitFromWord(word: String): String? {
    val w = word.lowercase()
    return when {
        w.startsWith("milligram") || w == "mg" -> "mg"
        w.startsWith("millilit") || w == "ml" -> "ml"
        w.startsWith("microgram") || w == "mcg" -> "mcg"
        w.startsWith("gram") || w == "g" -> "g"
        w == "iu" -> "IU"
        w.startsWith("drop") -> "drops"
        w.startsWith("teaspoon") || w == "tsp" -> "tsp"
        w.startsWith("puff") -> "puff(s)"
        w.startsWith("tablet") -> "tablet(s)"
        w.startsWith("capsule") -> "capsule(s)"
        else -> null
    }
}

/** Understands sentences like "Panadol 500 mg twice a day". */
private fun parseVoice(spoken: String): VoiceResult {
    val ic = RegexOption.IGNORE_CASE
    var text = spoken.trim()

    // 1) How many times per day
    var times: Int? = null
    val freqRules = listOf(
        Regex("\\b(once|one time|1 time)( a day| per day| daily)?\\b", ic) to 1,
        Regex("\\b(twice|two times|2 times)( a day| per day| daily)?\\b", ic) to 2,
        Regex("\\b(thrice|three times|3 times)( a day| per day| daily)?\\b", ic) to 3,
        Regex("\\b(four times|4 times)( a day| per day| daily)?\\b", ic) to 4
    )
    for ((regex, n) in freqRules) {
        if (regex.containsMatchIn(text)) {
            times = n
            text = text.replace(regex, " ")
            break
        }
    }
    text = text.replace(Regex("\\b(daily|every day|a day|per day)\\b", ic), " ")

    // 2) Amount and unit, e.g. "500 mg", "5 milliliters"
    var amount = ""
    var unit: String? = null
    val amountUnit = Regex(
        "(\\d+(?:\\.\\d+)?)\\s*(milligrams?|milliliters?|millilitres?|micrograms?|" +
                "grams?|teaspoons?|tablets?|capsules?|puffs?|drops?|mcg|mg|ml|tsp|iu|g)\\b",
        ic
    )
    val match = amountUnit.find(text)
    if (match != null) {
        amount = match.groupValues[1]
        unit = unitFromWord(match.groupValues[2])
        text = text.removeRange(match.range)
    } else {
        // Only a number was spoken, e.g. "Panadol 500"
        val numberOnly = Regex("\\b(\\d+(?:\\.\\d+)?)\\b").find(text)
        if (numberOnly != null) {
            amount = numberOnly.groupValues[1]
            text = text.removeRange(numberOnly.range)
        }
    }

    // 3) What is left is the medicine name
    text = text.replace(Regex("\\b(add|medicine|medication|please|take)\\b", ic), " ")
    val name = text.replace(Regex("\\s+"), " ").trim()
        .replaceFirstChar { it.uppercase() }

    return VoiceResult(name, amount, unit, times)
}

private fun defaultTimes(count: Int): List<Pair<Int, Int>> = when (count) {
    1 -> listOf(8 to 0)
    2 -> listOf(8 to 0, 20 to 0)
    3 -> listOf(8 to 0, 14 to 0, 20 to 0)
    else -> listOf(8 to 0, 12 to 0, 16 to 0, 20 to 0)
}

// Times and days are kept as text so they survive screen rotation
private fun encodeTimes(times: List<Pair<Int, Int>>): String =
    times.joinToString(";") { "${it.first}:${it.second}" }

private fun decodeTimes(text: String): List<Pair<Int, Int>> =
    text.split(";").filter { it.isNotBlank() }.map {
        val (h, m) = it.split(":")
        h.toInt() to m.toInt()
    }

/**
 * initial == null  -> adding a new medicine
 * initial != null  -> editing a whole medicine (all of its doses)
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddMedicineScreen(
    initial: List<Dose>?,
    voiceText: String?,
    onMic: () -> Unit,
    onVoiceUsed: () -> Unit,
    onSave: (MedicineInput) -> Unit,
    modifier: Modifier = Modifier
) {
    val first = initial?.firstOrNull()
    val isEdit = first != null
    val parts = splitName(first?.name ?: "")

    val todayStr = LocalDate.now().toString()
    val tomorrowStr = LocalDate.now().plusDays(1).toString()
    val initialStart = first?.startDate?.takeIf { it.isNotBlank() } ?: todayStr

    var name by rememberSaveable { mutableStateOf(parts.first) }
    var amount by rememberSaveable { mutableStateOf(parts.second) }
    var unit by rememberSaveable { mutableStateOf(parts.third) }
    var heard by rememberSaveable { mutableStateOf("") }
    var noteText by rememberSaveable { mutableStateOf(first?.note ?: "") }

    // Course: start date and length in days (0 = ongoing)
    var startDate by rememberSaveable { mutableStateOf(initialStart) }
    var courseDays by rememberSaveable {
        mutableStateOf(
            if (first == null || first.endDate.isBlank()) 0
            else (ChronoUnit.DAYS.between(
                LocalDate.parse(initialStart), LocalDate.parse(first.endDate)
            ) + 1).toInt().coerceAtLeast(1)
        )
    }
    // Text of the "type the number of days" box (filled when the length is not one of the chips)
    var customDays by rememberSaveable {
        mutableStateOf(
            if (COURSE_CHIPS.any { it.first == courseDays }) "" else courseDays.toString()
        )
    }
    val endDate =
        if (courseDays > 0) LocalDate.parse(startDate).plusDays((courseDays - 1).toLong()).toString()
        else ""

    var daysText by rememberSaveable {
        mutableStateOf((first?.days ?: ALL_DAYS).sorted().joinToString(","))
    }
    val days = daysText.split(",").filter { it.isNotBlank() }.map { it.toInt() }.toSet()

    var stockText by rememberSaveable {
        mutableStateOf(first?.stock?.takeIf { it >= 0 }?.toString() ?: "")
    }
    var count by rememberSaveable { mutableStateOf(initial?.size?.coerceIn(1, 4) ?: 1) }
    var timesText by rememberSaveable {
        mutableStateOf(
            encodeTimes(
                initial?.map { it.hour to it.minute } ?: defaultTimes(1)
            )
        )
    }
    val times = decodeTimes(timesText)
    var pickerIndex by rememberSaveable { mutableStateOf<Int?>(null) }

    // When the microphone returns text, fill in the form
    LaunchedEffect(voiceText) {
        val spoken = voiceText ?: return@LaunchedEffect
        val r = parseVoice(spoken)
        if (r.name.isNotBlank()) name = r.name.take(MAX_NAME)
        if (r.amount.isNotBlank()) {
            amount = r.amount.take(6)
            r.unit?.let { unit = it }
        }
        r.timesPerDay?.let { n ->
            count = n
            timesText = encodeTimes(defaultTimes(n))
        }
        heard = spoken
        onVoiceUsed()
    }

    // Final name shown everywhere in the app, e.g. "Panadol 500 mg"
    val cleanAmount = amount.trimEnd('.')
    val fullName =
        if (cleanAmount.isBlank()) name.trim() else "${name.trim()} $cleanAmount $unit"

    // Warn when a time is already more than 30 minutes past today (new medicines only)
    val nowMinutes = LocalTime.now().let { it.hour * 60 + it.minute }
    val timePassedToday = !isEdit &&
            startDate <= todayStr &&
            LocalDate.now().dayOfWeek.value in days &&
            times.any { nowMinutes - (it.first * 60 + it.second) >= TAKEN_WINDOW_MIN }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = if (!isEdit) "Add medicine" else "Edit medicine",
            fontSize = 22.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(16.dp))

        // Voice input
        FilledTonalButton(
            onClick = onMic,
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp)
        ) {
            Text("🎤  Speak to fill the form")
        }
        Spacer(Modifier.height(6.dp))
        Text(
            text = if (heard.isBlank()) "Say for example: Panadol 500 mg twice a day"
            else "Heard: \"$heard\"",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(16.dp))

        OutlinedTextField(
            value = name,
            onValueChange = { name = it.take(MAX_NAME) },
            label = { Text("Medicine name") },
            placeholder = { Text("e.g. Panadol") },
            supportingText = { Text("${name.length}/$MAX_NAME") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )

        Spacer(Modifier.height(16.dp))
        OutlinedTextField(
            value = amount,
            onValueChange = { v ->
                val cleaned = v.filter { it.isDigit() || it == '.' }
                // allow only one decimal point
                if (cleaned.count { it == '.' } <= 1) amount = cleaned.take(6)
            },
            label = { Text("Dose amount (optional)") },
            placeholder = { Text("e.g. 500") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )

        Spacer(Modifier.height(12.dp))
        Text(
            "Unit",
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            UNITS.forEach { u ->
                FilterChip(
                    selected = unit == u,
                    onClick = { unit = u },
                    label = { Text(u) }
                )
            }
        }

        if (name.isNotBlank()) {
            Spacer(Modifier.height(8.dp))
            Text(
                "Will show as: $fullName",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.fillMaxWidth()
            )
        }

        Spacer(Modifier.height(24.dp))
        Text(
            "Repeat on",
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            listOf("M", "T", "W", "T", "F", "S", "S").forEachIndexed { index, letter ->
                val day = index + 1
                DayChip(
                    label = letter,
                    selected = day in days,
                    onClick = {
                        val newDays = if (day in days) days - day else days + day
                        daysText = newDays.sorted().joinToString(",")
                    }
                )
            }
        }

        // Course length
        Spacer(Modifier.height(24.dp))
        Text(
            "Course length",
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            COURSE_CHIPS.forEach { (d, label) ->
                FilterChip(
                    selected = courseDays == d,
                    onClick = {
                        courseDays = d
                        customDays = ""
                    },
                    label = { Text(label) }
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = customDays,
            onValueChange = { v ->
                val digits = v.filter(Char::isDigit).take(4)
                customDays = digits
                val n = digits.toIntOrNull()
                if (n != null && n >= 1) courseDays = n.coerceAtMost(MAX_COURSE_DAYS)
            },
            label = { Text("Or type the number of days") },
            placeholder = { Text("e.g. 92") },
            supportingText = {
                Text("1 month = 30 days, 1 year = 365 days (up to $MAX_COURSE_DAYS)")
            },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = startDate == todayStr,
                onClick = { startDate = todayStr },
                label = { Text("Starts today") }
            )
            FilterChip(
                selected = startDate == tomorrowStr,
                onClick = { startDate = tomorrowStr },
                label = { Text("Starts tomorrow") }
            )
        }
        Spacer(Modifier.height(4.dp))
        Text(
            text = "Starts ${shortDate(startDate)}" +
                    (if (endDate.isNotEmpty())
                        " · Ends ${shortDate(endDate)} ($courseDays days)"
                    else " · Ongoing"),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.fillMaxWidth()
        )

        Spacer(Modifier.height(24.dp))
        OutlinedTextField(
            value = stockText,
            onValueChange = { stockText = it.filter(Char::isDigit).take(4) },
            label = { Text("Tablets in stock (optional)") },
            supportingText = { Text("You get a refill alert when $LOW_STOCK or fewer are left") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )

        // How many times per day
        Spacer(Modifier.height(24.dp))
        Text(
            "Times per day",
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            (1..4).forEach { n ->
                FilterChip(
                    selected = times.size == n,
                    onClick = {
                        if (times.size != n) {
                            count = n
                            timesText = encodeTimes(defaultTimes(n))
                        }
                    },
                    label = { Text("${n}x") }
                )
            }
        }

        Spacer(Modifier.height(16.dp))
        Text(
            if (times.size > 1) "Dose times" else "Time to take it",
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(8.dp))
        times.forEachIndexed { index, (h, m) ->
            OutlinedButton(
                onClick = { pickerIndex = index },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp)
            ) {
                Text(
                    if (times.size > 1) "Dose ${index + 1}:  ${formatTime(h, m)}"
                    else formatTime(h, m)
                )
            }
        }

        if (timePassedToday) {
            Spacer(Modifier.height(8.dp))
            Text(
                "Some of these times are already more than $TAKEN_WINDOW_MIN minutes past. " +
                        "Taken only works for $TAKEN_WINDOW_MIN minutes after a dose time, " +
                        "so those doses start tomorrow.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.fillMaxWidth()
            )
        }

        // Note
        Spacer(Modifier.height(24.dp))
        Text(
            "Note",
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            NOTE_SUGGESTIONS.forEach { s ->
                FilterChip(
                    selected = noteText == s,
                    onClick = { noteText = if (noteText == s) "" else s },
                    label = { Text(s) }
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = noteText,
            onValueChange = { noteText = it.take(MAX_NOTE) },
            label = { Text("Note (optional)") },
            placeholder = { Text("e.g. Take with a glass of milk") },
            supportingText = { Text("${noteText.length}/$MAX_NOTE") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )

        Spacer(Modifier.height(24.dp))
        Button(
            onClick = {
                onSave(
                    MedicineInput(
                        name = fullName,
                        times = times.sortedBy { it.first * 60 + it.second },
                        days = days,
                        stock = stockText.toIntOrNull() ?: -1,
                        startDate = startDate,
                        endDate = endDate,
                        note = noteText.trim()
                    )
                )
            },
            enabled = name.isNotBlank() && days.isNotEmpty(),
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp)
        ) {
            Text(if (!isEdit) "Save medicine" else "Save changes")
        }
    }

    pickerIndex?.let { index ->
        if (index in times.indices) {
            val state = rememberTimePickerState(
                initialHour = times[index].first,
                initialMinute = times[index].second,
                is24Hour = false
            )
            AlertDialog(
                onDismissRequest = { pickerIndex = null },
                title = { Text("Select time") },
                text = { TimePicker(state = state) },
                confirmButton = {
                    TextButton(onClick = {
                        val updated = times.toMutableList()
                        updated[index] = state.hour to state.minute
                        timesText = encodeTimes(updated)
                        pickerIndex = null
                    }) { Text("OK") }
                },
                dismissButton = {
                    TextButton(onClick = { pickerIndex = null }) { Text("Cancel") }
                }
            )
        }
    }
}

/* ------------------------------ HISTORY ------------------------------ */

private fun dayLabel(date: String): String {
    val d = LocalDate.parse(date)
    val today = LocalDate.now()
    return when (d) {
        today -> "Today"
        today.minusDays(1) -> "Yesterday"
        else -> d.format(DateTimeFormatter.ofPattern("EEE, d MMM"))
    }
}

/** Bar chart of the last 7 days: taken (green), skipped (amber) and missed (red). */
@Composable
fun WeeklyChart(history: List<HistoryEntry>, modifier: Modifier = Modifier) {
    val colors = statusColors()
    val today = LocalDate.now()
    val days = (6 downTo 0).map { today.minusDays(it.toLong()) }
    val counts = days.map { d ->
        val entries = history.filter { it.date == d.toString() }
        Triple(
            entries.count { it.status == Status.TAKEN },
            entries.count { it.status == Status.SKIPPED },
            entries.count { it.status == Status.MISSED }
        )
    }
    val maxTotal = maxOf(1, counts.maxOf { it.first + it.second + it.third })
    val barArea = 110.dp

    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant
        )
    ) {
        Column(Modifier.padding(16.dp)) {
            Text("THIS WEEK", style = MaterialTheme.typography.labelLarge)
            Spacer(Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Bottom
            ) {
                days.forEachIndexed { i, d ->
                    val (t, s, m) = counts[i]
                    val total = t + s + m
                    val isToday = d == today

                    Column(
                        modifier = Modifier.weight(1f),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = if (total > 0) "$total" else " ",
                            style = MaterialTheme.typography.labelSmall
                        )
                        Spacer(Modifier.height(2.dp))
                        Box(
                            modifier = Modifier
                                .height(barArea)
                                .width(22.dp),
                            contentAlignment = Alignment.BottomCenter
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(4.dp))
                            ) {
                                if (m > 0) {
                                    Box(
                                        Modifier
                                            .fillMaxWidth()
                                            .height(barArea * (m.toFloat() / maxTotal))
                                            .background(colors.missed)
                                    )
                                }
                                if (s > 0) {
                                    Box(
                                        Modifier
                                            .fillMaxWidth()
                                            .height(barArea * (s.toFloat() / maxTotal))
                                            .background(colors.skipped)
                                    )
                                }
                                if (t > 0) {
                                    Box(
                                        Modifier
                                            .fillMaxWidth()
                                            .height(barArea * (t.toFloat() / maxTotal))
                                            .background(colors.taken)
                                    )
                                }
                            }
                        }
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = DAY_NAMES[d.dayOfWeek.value - 1],
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = if (isToday) FontWeight.Bold else FontWeight.Normal,
                            color = if (isToday) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            Spacer(Modifier.height(12.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                listOf(
                    "Taken" to colors.taken,
                    "Skipped" to colors.skipped,
                    "Missed" to colors.missed
                ).forEach { (label, color) ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            Modifier
                                .size(10.dp)
                                .background(color, CircleShape)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(label, style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }
    }
}

@Composable
fun HistoryScreen(
    history: List<HistoryEntry>,
    doses: List<Dose>,
    onClear: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = statusColors()
    val today = LocalDate.now()
    val todayText = today.toString()
    val nowMinutes = rememberNowMinutes()
    var confirmClear by remember { mutableStateOf(false) }
    var viewing by remember { mutableStateOf<HistoryEntry?>(null) }

    // The percentage only counts finished doses (taken, skipped, missed)
    val cutoff = today.minusDays(6).toString()
    val recent = history.filter { it.date >= cutoff }
    val takenCount = recent.count { it.status == Status.TAKEN }
    val percent = if (recent.isEmpty()) 0 else takenCount * 100 / recent.size

    // Today's doses that are still waiting for Taken or Skip
    val doneToday = history.filter { it.date == todayText }.map { it.doseId }.toSet()
    val pending = doses
        .filter { it.isScheduledOn(today) && it.status == Status.DUE && it.id !in doneToday }
        .map { HistoryEntry(todayText, it.id, it.name, it.hour, it.minute, Status.DUE) }

    val all = (history + pending).sortedWith(
        compareByDescending<HistoryEntry> { it.date }
            .thenBy { it.hour * 60 + it.minute }
    )
    val grouped = all.groupBy { it.date }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "History",
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f)
                )
                if (history.isNotEmpty()) {
                    TextButton(onClick = { confirmClear = true }) {
                        Icon(Icons.Default.Delete, contentDescription = null)
                        Spacer(Modifier.width(4.dp))
                        Text("Clear")
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
        }

        if (recent.isNotEmpty()) {
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer
                    )
                ) {
                    Column(Modifier.padding(16.dp)) {
                        Text("LAST 7 DAYS", style = MaterialTheme.typography.labelLarge)
                        Text("$percent% taken", fontSize = 24.sp, fontWeight = FontWeight.Bold)
                        Text("$takenCount of ${recent.size} finished doses")
                    }
                }
                Spacer(Modifier.height(8.dp))
            }
            item {
                WeeklyChart(history)
                Spacer(Modifier.height(8.dp))
            }
        }

        if (all.isEmpty()) {
            item {
                Text(
                    "No history yet. Doses you take, skip or miss will appear here.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        grouped.forEach { (date, entries) ->
            item(key = "header-$date") {
                Text(
                    text = dayLabel(date),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(top = 12.dp, bottom = 4.dp)
                )
            }
            items(items = entries, key = { "$date-${it.doseId}" }) { e ->
                val (symbol, label, color) = when (e.status) {
                    Status.TAKEN -> Triple("✓", "Taken", colors.taken)
                    Status.SKIPPED -> Triple("–", "Skipped", colors.skipped)
                    Status.MISSED -> Triple("✕", "Missed", colors.missed)
                    Status.DUE -> {
                        val past = nowMinutes - (e.hour * 60 + e.minute)
                        when {
                            e.date == todayText && past >= OVERDUE_AFTER_MIN ->
                                Triple("!", "Overdue", colors.missed)
                            e.date == todayText && past >= 0 ->
                                Triple("●", "Due now", colors.due)
                            else -> Triple("•", "Upcoming", colors.due)
                        }
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(symbol, color = color, fontSize = 20.sp)
                    Column(Modifier.weight(1f)) {
                        Text(
                            e.name,
                            fontWeight = FontWeight.Medium,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            e.timeText,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (e.photo.isNotEmpty()) {
                        PhotoThumb(path = e.photo, onClick = { viewing = e })
                    }
                    Text(label, color = color, style = MaterialTheme.typography.labelMedium)
                }
                HorizontalDivider()
            }
        }
    }

    viewing?.let { e ->
        AlertDialog(
            onDismissRequest = { viewing = null },
            title = {
                Text(e.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
            },
            text = {
                val bitmap = remember(e.photo) { loadPhoto(e.photo, 900) }
                Column {
                    if (bitmap != null) {
                        Image(
                            bitmap = bitmap.asImageBitmap(),
                            contentDescription = "Photo of ${e.name}",
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 420.dp)
                        )
                    } else {
                        Text("The photo could not be found.")
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "${dayLabel(e.date)} · ${e.timeText}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { viewing = null }) { Text("Close") }
            }
        )
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("Clear history?") },
            text = {
                Text(
                    "All taken, skipped and missed records and their photos will be deleted. " +
                            "Your medicines are not affected. This cannot be undone."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    onClear()
                    confirmClear = false
                }) { Text("Clear") }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) { Text("Cancel") }
            }
        )
    }
}

/* ------------------------------ SETTINGS ------------------------------ */

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    name: String,
    snooze: Int,
    hideOnLock: Boolean,
    requirePhoto: Boolean,
    parentReport: Boolean,
    parentPhone: String,
    smsAllowed: Boolean,
    onNameChange: (String) -> Unit,
    onSnoozeChange: (Int) -> Unit,
    onHideOnLockChange: (Boolean) -> Unit,
    onRequirePhotoChange: (Boolean) -> Unit,
    onParentReportChange: (Boolean) -> Unit,
    onParentPhoneChange: (String) -> Unit,
    onTestReport: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp)
    ) {
        Text("Settings", fontSize = 22.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(16.dp))

        OutlinedTextField(
            value = name,
            onValueChange = { onNameChange(it.take(30)) },
            label = { Text("Your name") },
            supportingText = { Text("Shown in the greeting and in the parent's report") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )

        Spacer(Modifier.height(24.dp))
        Text("Snooze time", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(5, 10, 15).forEach { minutes ->
                FilterChip(
                    selected = snooze == minutes,
                    onClick = { onSnoozeChange(minutes) },
                    label = { Text("$minutes min") }
                )
            }
        }
        Spacer(Modifier.height(4.dp))
        Text(
            "Snooze always ends before the $TAKEN_WINDOW_MIN minutes for Taken are over.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Spacer(Modifier.height(24.dp))
        Text("Taken", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Require a photo to mark Taken")
                Text(
                    "A dose becomes Taken only after you take a photo with the camera " +
                            "(Home button, voice and notification). Turn this off if your " +
                            "phone has no camera.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(Modifier.width(12.dp))
            Switch(checked = requirePhoto, onCheckedChange = onRequirePhotoChange)
        }
        Spacer(Modifier.height(4.dp))
        Text(
            "Taken works only for $TAKEN_WINDOW_MIN minutes from the dose time. " +
                    "After that the dose is marked Missed.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Spacer(Modifier.height(24.dp))
        Text("Parent report", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Send a report to a parent by SMS")
                Text(
                    "A text message is sent when a dose is taken, skipped or missed. " +
                            "This phone needs a SIM with credit.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(Modifier.width(12.dp))
            Switch(checked = parentReport, onCheckedChange = onParentReportChange)
        }
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = parentPhone,
            onValueChange = { v ->
                onParentPhoneChange(v.filter { it.isDigit() || it == '+' }.take(16))
            },
            label = { Text("Parent's phone number") },
            placeholder = { Text("e.g. +923001234567") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        if (parentReport && !smsAllowed) {
            Spacer(Modifier.height(4.dp))
            Text(
                "SMS permission is needed. Press the test button and allow it.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
        }
        Spacer(Modifier.height(8.dp))
        OutlinedButton(onClick = onTestReport) { Text("Send test message") }

        Spacer(Modifier.height(24.dp))
        Text("Privacy", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Hide medicine name on lock screen")
                Text(
                    "The name and the Taken / Snooze / Skip buttons appear after you unlock the phone",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(Modifier.width(12.dp))
            Switch(checked = hideOnLock, onCheckedChange = onHideOnLockChange)
        }
    }
}