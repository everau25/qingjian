/*
 * QingJian (青笺记) — Local-first Pure-Root Bookkeeping
 * Copyright (C) 2026 evenau25
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */
package com.evenau25.qingjian.ui.components

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import com.evenau25.qingjian.ui.lock.LocalAppLocked
import com.evenau25.qingjian.ui.theme.JadeRadii
import com.evenau25.qingjian.ui.theme.LocalJadeColors

/** Immutable confirmation copy for a two-step destructive action dialog. */
data class DeleteConfirmSpec(
    val title: String,
    val message: String,
    val confirmLabel: String = "删除",
    val dismissLabel: String = "取消",
)

/**
 * Reusable lightweight two-step delete confirmation dialog shared across management screens
 * so destructive icon taps always require explicit user confirmation.
 */
@Composable
fun ConfirmDeleteDialog(
    title: String,
    message: String,
    confirmLabel: String = "删除",
    dismissLabel: String = "取消",
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    if (LocalAppLocked.current) return
    val jade = LocalJadeColors.current
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(JadeRadii.hero),
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        title = { Text(title) },
        text = { Text(message) },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(dismissLabel)
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(confirmLabel, color = jade.statusError)
            }
        },
    )
}

/** Overload accepting a pre-built [DeleteConfirmSpec]. */
@Composable
fun ConfirmDeleteDialog(
    spec: DeleteConfirmSpec,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    ConfirmDeleteDialog(
        title = spec.title,
        message = spec.message,
        confirmLabel = spec.confirmLabel,
        dismissLabel = spec.dismissLabel,
        onConfirm = onConfirm,
        onDismiss = onDismiss,
    )
}
