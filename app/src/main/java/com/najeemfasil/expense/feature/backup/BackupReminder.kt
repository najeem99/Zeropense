package com.najeemfasil.expense.feature.backup

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import com.najeemfasil.expense.core.formatDate
import com.najeemfasil.expense.data.LocalBackups
import com.najeemfasil.expense.data.LocalDb
import com.najeemfasil.expense.data.db.hasUserData
import com.najeemfasil.expense.ui.components.AlertButton
import com.najeemfasil.expense.ui.components.AlertStyle
import com.najeemfasil.expense.ui.components.LocalAlerts
import com.najeemfasil.expense.ui.navigation.LocalNavigator
import com.najeemfasil.expense.ui.navigation.Routes
import kotlinx.coroutines.delay

/**
 * Asks for a backup when the app opens and none was saved within the chosen interval (weekly
 * by default). Debts and the SMS setup can't be read back from the inbox, so losing the phone
 * or uninstalling without a backup loses them.
 */
@Composable
fun BackupReminder() {
    val backups = LocalBackups.current ?: return
    val db = LocalDb.current
    val alerts = LocalAlerts.current
    val nav = LocalNavigator.current
    LaunchedEffect(backups) {
        // Let the first screen settle (and the splash go away) first.
        delay(1500)
        val hasData = db.read { hasUserData(it) }
        if (!backups.isBackupDue(hasData) || alerts.current != null) return@LaunchedEffect
        val last = backups.lastBackupAt
        alerts.show(
            "Time to back up",
            (if (last > 0) "Your last backup was on ${formatDate(last)}. " else "You haven’t saved a backup yet. ") +
                "Your debts and SMS setup aren’t in your SMS, so they’re lost if the phone is lost or the app is " +
                "uninstalled without one. Turn on the automatic backup file and this reminder stops.",
            listOf(
                AlertButton("Later", AlertStyle.Cancel) { backups.snoozeReminder() },
                AlertButton("Back up now") { nav.push(Routes.BACKUP) }
            )
        )
    }
}
