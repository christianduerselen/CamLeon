package de.camleon

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.util.Log

/**
 * The two callbacks of a self-update ([AppUpdate]):
 *  - the package installer's answer to the committed session: "needs the user's confirmation" (its dialog
 *    is opened — CamLeon is in front at that moment), or a failure / the user's "cancel";
 *  - "this app was replaced": the new version runs for a moment in the background. Android does not let
 *    it open its window or its camera from there, so it posts a notification that opens CamLeon.
 */
class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            AppUpdate.ACTION_INSTALL_STATUS -> when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    val confirm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                        else @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_INTENT)
                    runCatching { context.startActivity(confirm!!.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                        .onFailure { Log.w(TAG, "confirmation dialog: $it"); AppUpdate.installFailed(context, "could not open Android's confirmation dialog") }
                }
                PackageInstaller.STATUS_SUCCESS -> Log.i(TAG, "installed")   // normally not seen: the process is replaced first
                else -> {
                    val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                    Log.w(TAG, "install status $status: $msg")
                    AppUpdate.installFailed(context, if (status == PackageInstaller.STATUS_FAILURE_ABORTED) "cancelled" else (msg ?: "status $status"))
                }
            }
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                // Only after a self-update: an installation over adb or from the browser needs no reminder.
                val version = AppUpdate.takePendingVersion(context) ?: return
                Log.i(TAG, "updated to $version (now ${BuildConfig.VERSION_NAME})")
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.createNotificationChannel(NotificationChannel(CHANNEL, context.getString(R.string.update_channel), NotificationManager.IMPORTANCE_HIGH))
                val open = PendingIntent.getActivity(
                    context, 2, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
                runCatching {
                    nm.notify(NOTIFICATION_ID, Notification.Builder(context, CHANNEL)
                        .setSmallIcon(android.R.drawable.stat_sys_download_done)
                        .setContentTitle(context.getString(R.string.update_done_title, BuildConfig.VERSION_NAME))
                        .setContentText(context.getString(R.string.update_done_text))
                        .setContentIntent(open)
                        .setAutoCancel(true)
                        .build())
                }.onFailure { Log.w(TAG, "notification: $it") }
            }
        }
    }

    private companion object {
        const val TAG = "UpdateReceiver"
        const val CHANNEL = "update"
        const val NOTIFICATION_ID = 2
    }
}
