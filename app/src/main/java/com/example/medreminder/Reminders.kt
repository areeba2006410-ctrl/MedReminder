package com.example.medreminder

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import android.telephony.SmsManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

const val EXTRA_ID = "dose_id"
const val EXTRA_KIND = "alarm_kind"
const val EXTRA_PHOTO_DOSE = "photo_dose_id"
const val ACTION_TAKEN = "com.example.medreminder.TAKEN"
const val ACTION_SNOOZE = "com.example.medreminder.SNOOZE"
const val ACTION_SKIP = "com.example.medreminder.SKIP"
const val ACTION_PHOTO = "com.example.medreminder.PHOTO_TAKEN"

// What an alarm is for
const val KIND_DAILY = 0    // the dose time (ring 1)
const val KIND_SNOOZE = 1   // ring again after Snooze
const val KIND_RING2 = 2    // second ring
const val KIND_RING3 = 3    // third ring
const val KIND_OVERDUE = 4  // dose becomes overdue
const val KIND_MISSED = 5   // the Taken window is over

/** Minutes between the 3 rings. */
const val RING_GAP_MIN = 2

/** Minutes after the dose time when the dose is counted as overdue. */
const val OVERDUE_AFTER_MIN = 5

/** "Taken" can be pressed only for this many minutes from the dose time. */
const val TAKEN_WINDOW_MIN = 30

private const val PREFS = "med_prefs"

/* Privacy setting: hide the medicine name while the phone is locked */
fun getHideOnLock(c: Context): Boolean =
    c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("hide_on_lock", true)

fun setHideOnLock(c: Context, value: Boolean) {
    c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        .edit().putBoolean("hide_on_lock", value).apply()
}

/* When true, a dose can only be marked Taken after a photo is taken with the camera */
fun getRequirePhoto(c: Context): Boolean =
    c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("require_photo", true)

fun setRequirePhoto(c: Context, value: Boolean) {
    c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        .edit().putBoolean("require_photo", value).apply()
}

/* Parent report: an SMS is sent to the parent when a dose is taken, skipped or missed */
fun getParentReport(c: Context): Boolean =
    c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("parent_report", false)

fun setParentReport(c: Context, value: Boolean) {
    c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        .edit().putBoolean("parent_report", value).apply()
}

fun getParentPhone(c: Context): String =
    c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("parent_phone", "") ?: ""

fun setParentPhone(c: Context, value: String) {
    c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        .edit().putString("parent_phone", value).apply()
}

/** Sends the text messages to the parent. */
object ParentReport {

    fun canSend(c: Context): Boolean =
        ContextCompat.checkSelfPermission(c, Manifest.permission.SEND_SMS) ==
                PackageManager.PERMISSION_GRANTED

    private fun sendSms(c: Context, number: String, text: String): Boolean {
        return try {
            val sms: SmsManager = if (Build.VERSION.SDK_INT >= 31) {
                c.getSystemService(SmsManager::class.java) ?: return false
            } else {
                @Suppress("DEPRECATION")
                SmsManager.getDefault()
            }
            val parts = sms.divideMessage(text)
            sms.sendMultipartTextMessage(number, null, parts, null, null)
            true
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Tells the parent what happened to a dose.
     * Returns true if the message was handed to the phone for sending.
     */
    fun send(
        c: Context,
        dose: Dose,
        status: Status,
        date: String = LocalDate.now().toString()
    ): Boolean {
        if (!getParentReport(c)) return false
        val number = getParentPhone(c)
        if (number.length < 7 || !canSend(c)) return false

        val who = DoseStore.getName(c).trim().ifBlank { "Your child" }
        val now = LocalTime.now()
        val dateText = if (date == LocalDate.now().toString()) "" else ", ${shortDate(date)}"

        val text = when (status) {
            Status.TAKEN ->
                "Medicine Reminder: $who took ${dose.name} (due ${dose.timeText}) " +
                        "at ${formatTime(now.hour, now.minute)}."
            Status.SKIPPED ->
                "Medicine Reminder: $who skipped ${dose.name} (due ${dose.timeText}$dateText)."
            Status.MISSED ->
                "Medicine Reminder: $who did NOT take ${dose.name} " +
                        "(due ${dose.timeText}$dateText)."
            Status.DUE -> return false
        }
        return sendSms(c, number, text)
    }

    fun sendTest(c: Context): Boolean {
        val number = getParentPhone(c)
        if (number.length < 7 || !canSend(c)) return false
        return sendSms(
            c, number,
            "Medicine Reminder: this is a test message. You will get a report here " +
                    "when a dose is taken, skipped or missed."
        )
    }
}

object ReminderScheduler {

    private const val FLAGS = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE

    fun canExact(c: Context): Boolean =
        Build.VERSION.SDK_INT < 31 ||
                c.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()

    /** Every kind of alarm gets its own request code, so they never replace each other. */
    private fun pending(c: Context, id: Int, kind: Int): PendingIntent {
        val intent = Intent(c, ReminderReceiver::class.java)
            .putExtra(EXTRA_ID, id)
            .putExtra(EXTRA_KIND, kind)
        return PendingIntent.getBroadcast(c, id + kind * 100_000, intent, FLAGS)
    }

    /** A normal exact alarm. */
    private fun setAlarm(c: Context, millis: Long, pi: PendingIntent) {
        val am = c.getSystemService(AlarmManager::class.java)
        if (canExact(c)) {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, millis, pi)
        } else {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, millis, pi)
        }
    }

    /**
     * An "alarm clock" alarm. Android does not delay these when the phone is idle,
     * so the rings come on time (a small alarm icon may show in the status bar).
     */
    private fun setClockAlarm(c: Context, millis: Long, pi: PendingIntent) {
        val am = c.getSystemService(AlarmManager::class.java)
        if (canExact(c)) {
            val show = PendingIntent.getActivity(
                c, 7, Intent(c, MainActivity::class.java), FLAGS
            )
            am.setAlarmClock(AlarmManager.AlarmClockInfo(millis, show), pi)
        } else {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, millis, pi)
        }
    }

    /**
     * Schedules the next time this dose is due. It respects the chosen weekdays and the
     * course dates (a course that has not started yet, or has already ended).
     */
    fun schedule(c: Context, dose: Dose) {
        if (dose.days.isEmpty()) return

        val zone = ZoneId.systemDefault()
        val now = System.currentTimeMillis()
        var date = LocalDate.now()

        repeat(400) {
            if (dose.isScheduledOn(date)) {
                val millis = date.atTime(dose.hour, dose.minute)
                    .atZone(zone).toInstant().toEpochMilli()
                if (millis > now) {
                    setClockAlarm(c, millis, pending(c, dose.id, KIND_DAILY))
                    return
                }
            }
            date = date.plusDays(1)
        }

        // Nothing left to schedule (for example the course has ended)
        c.getSystemService(AlarmManager::class.java)
            .cancel(pending(c, dose.id, KIND_DAILY))
    }

    fun snooze(c: Context, id: Int, minutes: Int = 10) {
        setClockAlarm(
            c,
            System.currentTimeMillis() + minutes * 60_000L,
            pending(c, id, KIND_SNOOZE)
        )
    }

    /**
     * After ring 1: plans ring 2, ring 3, the "overdue" notice and the moment
     * the Taken window closes.
     */
    fun scheduleFollowUps(c: Context, dose: Dose) {
        val now = System.currentTimeMillis()
        val gap = RING_GAP_MIN * 60_000L

        setClockAlarm(c, now + gap, pending(c, dose.id, KIND_RING2))
        setClockAlarm(c, now + 2 * gap, pending(c, dose.id, KIND_RING3))
        setAlarm(c, now + OVERDUE_AFTER_MIN * 60_000L, pending(c, dose.id, KIND_OVERDUE))

        val doseTime = LocalDate.now().atTime(dose.hour, dose.minute)
            .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val missedAt = maxOf(doseTime + TAKEN_WINDOW_MIN * 60_000L, now + 60_000L)
        setAlarm(c, missedAt, pending(c, dose.id, KIND_MISSED))
    }

    /** Stops ring 2, ring 3 and the overdue notice (the Missed alarm stays). */
    fun cancelRings(c: Context, id: Int) {
        val am = c.getSystemService(AlarmManager::class.java)
        am.cancel(pending(c, id, KIND_RING2))
        am.cancel(pending(c, id, KIND_RING3))
        am.cancel(pending(c, id, KIND_OVERDUE))
    }

    /** Stops everything that follows ring 1 (used when a dose is taken or skipped). */
    fun cancelFollowUps(c: Context, id: Int) {
        cancelRings(c, id)
        c.getSystemService(AlarmManager::class.java)
            .cancel(pending(c, id, KIND_MISSED))
    }

    /** Removes every alarm of one dose. */
    fun cancel(c: Context, id: Int) {
        val am = c.getSystemService(AlarmManager::class.java)
        am.cancel(pending(c, id, KIND_DAILY))
        am.cancel(pending(c, id, KIND_SNOOZE))
        cancelFollowUps(c, id)
    }

    fun scheduleAll(c: Context, doses: List<Dose>) = doses.forEach { schedule(c, it) }
}

object Notifier {
    // New IDs on purpose: Android ignores changes to an existing channel
    private const val CHANNEL = "dose_reminders_v3"
    private const val OVERDUE_CHANNEL = "overdue_alerts"
    private const val REFILL_CHANNEL = "refill_alerts"
    private const val FLAGS = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE

    fun createChannel(c: Context) {
        val manager = c.getSystemService(NotificationManager::class.java)

        // Remove the old channels
        manager.deleteNotificationChannel("dose_reminders")
        manager.deleteNotificationChannel("dose_reminders_v2")

        val soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)

        val audioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()

        // Lock screen visibility is decided per notification, so it is not set here
        val channel = NotificationChannel(
            CHANNEL, "Medicine reminders", NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Alerts when it is time to take your medicine"
            setSound(soundUri, audioAttributes)
            enableVibration(true)
            vibrationPattern = longArrayOf(0, 500, 300, 500, 300, 500)
        }
        manager.createNotificationChannel(channel)

        val overdue = NotificationChannel(
            OVERDUE_CHANNEL, "Overdue doses", NotificationManager.IMPORTANCE_DEFAULT
        ).apply { description = "Tells you when a dose was not taken in time" }
        manager.createNotificationChannel(overdue)

        val refill = NotificationChannel(
            REFILL_CHANNEL, "Refill alerts", NotificationManager.IMPORTANCE_DEFAULT
        ).apply { description = "Tells you when a medicine is running low" }
        manager.createNotificationChannel(refill)
    }

    private fun canPost(c: Context): Boolean =
        Build.VERSION.SDK_INT < 33 ||
                ContextCompat.checkSelfPermission(c, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED

    /** Builds one dose notification (with Taken / Snooze / Skip buttons) and shows it. */
    private fun post(
        c: Context,
        dose: Dose,
        channel: String,
        category: String,
        highPriority: Boolean,
        title: String,
        text: String,
        publicTitle: String,
        publicText: String
    ) {
        val openApp = PendingIntent.getActivity(
            c, dose.id, Intent(c, MainActivity::class.java), FLAGS
        )

        fun action(name: String, offset: Int) = PendingIntent.getBroadcast(
            c, dose.id * 10 + offset,
            Intent(c, DoseActionReceiver::class.java)
                .setAction(name)
                .putExtra(EXTRA_ID, dose.id),
            FLAGS
        )

        val snoozeMinutes = DoseStore.getSnooze(c)

        val builder = NotificationCompat.Builder(c, channel)
            .setSmallIcon(android.R.drawable.ic_popup_reminder)
            .setContentTitle(title)
            .setContentText(text)
            .setSubText("Taken is open until ${dose.takenUntilText}")
            .setPriority(
                if (highPriority) NotificationCompat.PRIORITY_HIGH
                else NotificationCompat.PRIORITY_DEFAULT
            )
            .setCategory(category)
            .setAutoCancel(true)
            .setContentIntent(openApp)

        if (getRequirePhoto(c)) {
            // A photo is needed: this button opens the app and starts the camera
            val photoIntent = Intent(c, MainActivity::class.java)
                .setAction(ACTION_PHOTO)
                .putExtra(EXTRA_PHOTO_DOSE, dose.id)
                .addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP
                )
            builder.addAction(
                0, "Taken (photo)",
                PendingIntent.getActivity(c, dose.id + 600_000, photoIntent, FLAGS)
            )
        } else {
            builder.addAction(0, "Taken", action(ACTION_TAKEN, 1))
        }

        builder
            .addAction(0, "Snooze $snoozeMinutes min", action(ACTION_SNOOZE, 2))
            .addAction(0, "Skip", action(ACTION_SKIP, 3))

        // Show the note (for example "After food") when the notification is expanded
        if (dose.note.isNotBlank()) {
            builder.setStyle(
                NotificationCompat.BigTextStyle().bigText("$text\n${dose.note}")
            )
        }

        if (getHideOnLock(c)) {
            // On the lock screen show a generic message without the medicine name
            val publicVersion = NotificationCompat.Builder(c, channel)
                .setSmallIcon(android.R.drawable.ic_popup_reminder)
                .setContentTitle(publicTitle)
                .setContentText(publicText)
                .build()
            builder
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setPublicVersion(publicVersion)
        } else {
            builder.setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
        }

        // Same id every time, so ring 2, ring 3 and "overdue" replace the earlier one
        NotificationManagerCompat.from(c).notify(dose.id, builder.build())
    }

    /** ring = 1, 2 or 3 */
    fun show(c: Context, dose: Dose, ring: Int = 1) {
        if (!canPost(c)) return
        post(
            c, dose, CHANNEL, NotificationCompat.CATEGORY_ALARM, true,
            title = if (ring > 1) "Reminder $ring of 3" else "Time for your medicine",
            text = "${dose.name} • ${dose.timeText}",
            publicTitle = "Time for your medicine",
            publicText = "Unlock your phone to see details"
        )
    }

    fun showOverdue(c: Context, dose: Dose) {
        if (!canPost(c)) return
        post(
            c, dose, OVERDUE_CHANNEL, NotificationCompat.CATEGORY_REMINDER, false,
            title = "Overdue: medicine not taken",
            text = "${dose.name} • ${dose.timeText}",
            publicTitle = "A dose is overdue",
            publicText = "Unlock your phone to see details"
        )
    }

    /** The 30 minutes are over and the dose was not taken. */
    fun showMissed(c: Context, dose: Dose, parentInformed: Boolean) {
        if (!canPost(c)) return

        val openApp = PendingIntent.getActivity(
            c, dose.id, Intent(c, MainActivity::class.java), FLAGS
        )
        val text = "${dose.name} • ${dose.timeText} was not taken in time." +
                (if (parentInformed) " Your parent was informed." else "")

        val builder = NotificationCompat.Builder(c, OVERDUE_CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Missed dose")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setAutoCancel(true)
            .setContentIntent(openApp)

        if (getHideOnLock(c)) {
            val publicVersion = NotificationCompat.Builder(c, OVERDUE_CHANNEL)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle("Missed dose")
                .setContentText("Unlock your phone to see details")
                .build()
            builder
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setPublicVersion(publicVersion)
        }

        // Same id as the reminder, so it replaces the reminder (and its buttons)
        NotificationManagerCompat.from(c).notify(dose.id, builder.build())
    }

    fun showRefill(c: Context, dose: Dose) {
        if (!canPost(c)) return

        val openApp = PendingIntent.getActivity(
            c, dose.id + 200_000, Intent(c, MainActivity::class.java), FLAGS
        )

        val text =
            if (dose.stock == 0) "${dose.name} is finished. Time to refill."
            else "Only ${dose.stock} left of ${dose.name}. Refill soon."

        val builder = NotificationCompat.Builder(c, REFILL_CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Refill reminder")
            .setContentText(text)
            .setAutoCancel(true)
            .setContentIntent(openApp)

        if (getHideOnLock(c)) {
            val publicVersion = NotificationCompat.Builder(c, REFILL_CHANNEL)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle("Refill reminder")
                .setContentText("A medicine is running low")
                .build()
            builder
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setPublicVersion(publicVersion)
        }

        NotificationManagerCompat.from(c).notify(dose.id + 200_000, builder.build())
    }

    fun dismiss(c: Context, id: Int) = NotificationManagerCompat.from(c).cancel(id)
}

/** Fires at dose time, then for ring 2, ring 3, the overdue notice and the missed check. */
class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getIntExtra(EXTRA_ID, -1)
        val kind = intent.getIntExtra(EXTRA_KIND, KIND_DAILY)

        // Loading the dose also marks late doses as missed (and tells the parent)
        val dose = DoseStore.find(context, id) ?: return

        // Queue the next scheduled day (only the daily alarm repeats)
        if (kind == KIND_DAILY) ReminderScheduler.schedule(context, dose)

        // Do nothing if the dose is already taken / skipped / missed, or not scheduled today
        // (isScheduledOn also checks the weekday and the course dates)
        val pendingToday = dose.status == Status.DUE && dose.isScheduledOn(LocalDate.now())
        if (!pendingToday) return

        when (kind) {
            KIND_DAILY -> {
                Notifier.show(context, dose, 1)
                ReminderScheduler.scheduleFollowUps(context, dose)
            }
            KIND_SNOOZE -> Notifier.show(context, dose, 1)
            KIND_RING2 -> Notifier.show(context, dose, 2)
            KIND_RING3 -> Notifier.show(context, dose, 3)
            KIND_OVERDUE -> Notifier.showOverdue(context, dose)
            // KIND_MISSED: already handled while the dose was loaded above
        }
    }
}

/** Handles the Taken / Snooze / Skip buttons in the notification. */
class DoseActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getIntExtra(EXTRA_ID, -1)

        // A photo is required, so Taken can never be done from here
        // (an old notification may still show the plain Taken button)
        if (intent.action == ACTION_TAKEN && getRequirePhoto(context)) return

        when (intent.action) {
            ACTION_TAKEN -> {
                ReminderScheduler.cancelFollowUps(context, id)
                DoseStore.setStatus(context, id, Status.TAKEN)
            }
            ACTION_SKIP -> {
                ReminderScheduler.cancelFollowUps(context, id)
                DoseStore.setStatus(context, id, Status.SKIPPED)
            }
            ACTION_SNOOZE -> {
                // Stop ring 2 / ring 3, but keep the Missed alarm
                ReminderScheduler.cancelRings(context, id)
                val dose = DoseStore.find(context, id)
                if (dose != null) {
                    // The snooze must end before the Taken window closes
                    val minutesLeft = TAKEN_WINDOW_MIN - dose.minutesPastDue() - 1
                    val minutes = minOf(DoseStore.getSnooze(context), minutesLeft)
                    if (minutes >= 1) ReminderScheduler.snooze(context, id, minutes)
                }
            }
        }
        Notifier.dismiss(context, id)
    }
}

/** Re-creates all alarms after the phone restarts. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            ReminderScheduler.scheduleAll(context, DoseStore.load(context))
        }
    }
}