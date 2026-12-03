package tv.own.owntv.mobile.reminder

import android.Manifest
import android.app.Activity
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.app.NotificationManagerCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import tv.own.owntv.core.database.entity.ReminderEntity
import tv.own.owntv.core.customize.CustomizationStore
import tv.own.owntv.core.database.dao.ChannelDao
import tv.own.owntv.core.reminder.ReminderManager
import tv.own.owntv.core.settings.SettingsRepository
import tv.own.owntv.mobile.R
import java.text.DateFormat
import java.util.Date

/**
 * Programme reminders reaching a phone that is not looking.
 *
 * Core wakes the app when a reminder is due ([ReminderManager.due]); the television draws its prompt
 * over whatever is on screen, because a television is always looking. A phone is mostly in a pocket, so
 * while no screen of the app is open — or when the setting is Notify only, or Ask while the app is only
 * its Picture-in-Picture window — the reminder becomes a notification. A tap opens the app, where the
 * shell asks (or switches) as the setting says. One on a channel filed under a locked category is not
 * posted: the shade would show what the lock keeps out of sight. It stays due, and comes up in the app
 * once the PIN opens the category.
 */
object ReminderNotifier {

    private const val CHANNEL_ID = "owntv_reminders"

    // Written on the main thread by the lifecycle callbacks, read from the collectors' threads.
    @Volatile private var started = 0

    /** Whether a screen of the app is open; the shell's prompt covers that case. */
    val inForeground: Boolean get() = started > 0

    private val notified: MutableSet<Long> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    fun start(
        app: Application,
        scope: CoroutineScope,
        reminders: ReminderManager,
        settings: SettingsRepository,
        customize: CustomizationStore,
        channels: ChannelDao,
        /**
         * The app is only its Picture-in-Picture window, over another app, as the activity itself reports
         * it. It is still started, so the shell draws its prompt — inside that little window, where it
         * cannot be tapped.
         */
        inPip: StateFlow<Boolean>,
    ) {
        suspend fun sealed(r: ReminderEntity) = customize.sealsCategory(r.profileId, channels.getById(r.channelId)?.categoryId)
        // What is still due goes to the notification shade.
        suspend fun postWaiting() {
            reminders.due.value.filter { it.id !in notified }.forEach { r ->
                if (sealed(r)) return@forEach
                post(app, r)
                notified += r.id
            }
        }
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) { started++ }
            override fun onActivityStopped(activity: Activity) {
                started = (started - 1).coerceAtLeast(0)
                // Left with a prompt unanswered.
                if (started == 0) scope.launch { postWaiting() }
            }
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
        // Into the floating window: the app has been left as surely as when it stops, and a prompt asked
        // there cannot be answered. Switch still switches (in the window) and Notify has already posted,
        // so this is Ask's business only. Not read from the activity's own isInPictureInPictureMode on
        // pause: before Android 12 that is still false there when the window is entered on Home.
        scope.launch {
            inPip.collect { pip ->
                if (pip && settings.reminderMode.first() == SettingsRepository.ReminderMode.ASK) postWaiting()
            }
        }
        scope.launch {
            reminders.due.collect { due ->
                val mode = settings.reminderMode.first()
                due.filter { it.id !in notified }.forEach { r ->
                    if (sealed(r)) return@forEach
                    if (mode == SettingsRepository.ReminderMode.NOTIFY) {
                        post(app, r)
                        notified += r.id
                        reminders.dismiss(r.id)
                    } else if (!inForeground || (inPip.value && mode == SettingsRepository.ReminderMode.ASK)) {
                        post(app, r)
                        notified += r.id
                    }
                }
            }
        }
    }

    /** The prompt was answered in the app: its notification goes too. */
    fun cancel(context: Context, id: Long) = NotificationManagerCompat.from(context).cancel(id.toInt())

    private fun post(context: Context, r: ReminderEntity) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, context.getString(R.string.settings_reminders), NotificationManager.IMPORTANCE_HIGH),
        )
        val times = DateFormat.getTimeInstance(DateFormat.SHORT)
        val text = listOf(
            context.getString(R.string.content_live_time_range_plain, times.format(Date(r.startMs)), times.format(Date(r.stopMs))),
            r.channelName,
        ).joinToString(context.getString(R.string.content_epg_bits_separator))
        val open = context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
            PendingIntent.getActivity(context, r.id.toInt(), it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.owntv_notification)
            .setContentTitle(r.title)
            .setContentText(text)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()
        // Refused notification permission: the reminder still comes up in the app when it is opened.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        NotificationManagerCompat.from(context).notify(r.id.toInt(), notification)
    }
}
