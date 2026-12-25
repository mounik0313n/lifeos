package com.vaultflow.core

import android.app.NotificationManager
import android.os.Bundle
import android.util.Log
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.lifecycleScope
import com.vaultflow.shared.engines.ReminderEngine
import com.vaultflow.shared.onboarding.UserProfile
import com.vaultflow.shared.onboarding.UserProfileReader
import com.vaultflow.shared.ui.onboarding.RescheduleSheet
import com.vaultflow.shared.ui.theme.ThemeMode
import com.vaultflow.shared.ui.theme.VfTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * §7 "Reschedule" notification action (first-week fix). NOT exported: started only by the reminder
 * notification's explicit PendingIntent with one extra (the reminder id). Shows the shared [RescheduleSheet];
 * a pick moves the reminder and its task's due via [ReminderEngine.rescheduleWithItem] (events only, undoable).
 */
class RescheduleActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE) // shows a task title
        val reminderId = intent.getStringExtra(ReminderReceiver.EXTRA_REMINDER_ID)
        val app = application as VaultFlowApplication
        if (reminderId == null || !app.ensureUnlockedInit()) {
            finish()
            return
        }
        setContent {
            var title by remember { mutableStateOf<String?>(null) }
            var profile by remember { mutableStateOf(UserProfile()) }
            LaunchedEffect(reminderId) {
                withContext(Dispatchers.IO) {
                    val db = app.runtime.awaitReady().database
                    val itemId = db.vaultFlowQueries.selectReminderById(reminderId).executeAsOneOrNull()?.item_id
                    title = itemId?.let { db.vaultFlowQueries.selectItemById(it).executeAsOneOrNull()?.title }
                    profile = UserProfileReader(db).read()
                }
            }
            VfTheme(ThemeMode.SYSTEM) {
                RescheduleSheet(title, System.currentTimeMillis(), profile, onPick = { at -> move(app, reminderId, at) }, onCancel = { finish() })
            }
        }
    }

    private fun move(app: VaultFlowApplication, reminderId: String, atMs: Long) {
        lifecycleScope.launch {
            val newId = withContext(Dispatchers.IO) { app.awaitReminderEngine().rescheduleWithItem(reminderId, atMs) }
            Log.i(ReminderReceiver.TAG_REM, "RESCHEDULED id=$reminderId ok=${newId != null}")
            getSystemService(NotificationManager::class.java).cancel(ReminderEngine.stableRequestCode(reminderId))
            app.runtime.refreshStateAwait()
            finish()
        }
    }
}
