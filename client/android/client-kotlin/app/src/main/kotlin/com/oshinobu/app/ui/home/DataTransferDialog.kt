package com.oshinobu.app.ui.home

import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import com.oshinobu.app.R
import com.oshinobu.app.app
import com.oshinobu.app.ui.AuthTextField
import com.oshinobu.app.ui.ErrorLine
import com.oshinobu.app.ui.MutedText
import com.oshinobu.app.ui.theme.LocalAppColors
import com.oshinobu.core.backup.BackupException
import com.oshinobu.core.backup.BackupFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Перенос переписки на другой телефон: экспорт в файл .oshinobu под паролем и
 * импорт из него (ядро — core/backup). Куда сохранить и откуда взять файл,
 * человек выбирает в системном окне; передаёт файл сам.
 */
private sealed interface TransferStep {
    data object Menu : TransferStep
    data object ExportPassword : TransferStep
    data class ImportPassword(val uri: Uri) : TransferStep
    data object Working : TransferStep
}

/** Больше файл переноса без медиа не бывает: всё крупнее — не он. */
private const val MAX_FILE_BYTES = 512L * 1024 * 1024

@Composable
fun DataTransferDialog(onClose: () -> Unit) {
    val context = LocalContext.current
    val core = context.app.core
    val scope = rememberCoroutineScope()
    var step by remember { mutableStateOf<TransferStep>(TransferStep.Menu) }
    var error by remember { mutableStateOf<String?>(null) }
    // пароль экспорта ждёт, пока человек выбирает, куда сохранить
    var exportPassword by remember { mutableStateOf<String?>(null) }

    fun fail(e: Exception, back: TransferStep) {
        core.logger.log("Backup failed: ${e.javaClass.simpleName}")
        error = context.backupErrorText(e)
        step = back
    }

    val saveLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val password = exportPassword
        exportPassword = null
        if (uri == null || password == null) {
            step = TransferStep.ExportPassword
            return@rememberLauncherForActivityResult
        }
        step = TransferStep.Working
        scope.launch {
            try {
                withContext(Dispatchers.Default) {
                    val bytes = core.backup.export(password)
                    context.contentResolver.openOutputStream(uri, "wt")?.use { it.write(bytes) } ?: throw IOException("no output stream")
                    core.logger.log("Backup exported bytes=${bytes.size}")
                }
                Toast.makeText(context, context.getString(R.string.transfer_exported), Toast.LENGTH_LONG).show()
                onClose()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fail(e, TransferStep.ExportPassword)
            }
        }
    }

    val openLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            error = null
            step = TransferStep.ImportPassword(uri)
        }
    }

    fun import(uri: Uri, password: String) {
        step = TransferStep.Working
        scope.launch {
            try {
                val result = withContext(Dispatchers.Default) {
                    val bytes = readLimited(context, uri)
                    core.backup.import(bytes, password)
                }
                core.logger.log("Backup imported chats=${result.chats} messages=${result.messages}")
                val text = if (result.messages == 0) {
                    context.getString(R.string.transfer_importedNothing)
                } else {
                    context.getString(R.string.transfer_imported, result.messages, result.chats)
                }
                Toast.makeText(context, text, Toast.LENGTH_LONG).show()
                onClose()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fail(e, TransferStep.ImportPassword(uri))
            }
        }
    }

    val cancel = @Composable { DialogButton(stringResource(R.string.common_cancel), onClick = onClose) }
    when (val s = step) {
        TransferStep.Menu -> AppDialog(stringResource(R.string.transfer_title), onClose, confirm = cancel) {
            Column {
                MutedText(stringResource(R.string.transfer_body))
                Spacer(Modifier.height(8.dp))
                TransferAction(stringResource(R.string.transfer_export)) {
                    error = null
                    step = TransferStep.ExportPassword
                }
                TransferAction(stringResource(R.string.transfer_import)) { openLauncher.launch(arrayOf("*/*")) }
            }
        }

        TransferStep.ExportPassword -> {
            var password by remember { mutableStateOf("") }
            var confirm by remember { mutableStateOf("") }
            AppDialog(
                stringResource(R.string.transfer_exportPasswordTitle), onClose,
                confirm = {
                    DialogButton(stringResource(R.string.transfer_export)) {
                        error = when {
                            password.length < BackupFile.MIN_PASSWORD_LENGTH -> context.getString(R.string.transfer_passwordTooShort)
                            password != confirm -> context.getString(R.string.recovery_passwordsDontMatch)
                            else -> null
                        }
                        if (error != null) return@DialogButton
                        exportPassword = password
                        saveLauncher.launch("oshinobu-${core.session.login ?: "chats"}-${SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())}.${BackupFile.EXTENSION}")
                    }
                },
                dismiss = cancel,
            ) {
                Column {
                    AuthTextField(password, { password = it }, stringResource(R.string.transfer_passwordHint), password = true)
                    Spacer(Modifier.height(14.dp))
                    AuthTextField(confirm, { confirm = it }, stringResource(R.string.recovery_confirmPasswordHint), password = true)
                    Spacer(Modifier.height(10.dp))
                    MutedText(stringResource(R.string.transfer_exportPasswordNote), fontSize = 12)
                    ErrorLine(error)
                }
            }
        }

        is TransferStep.ImportPassword -> {
            var password by remember(s) { mutableStateOf("") }
            AppDialog(
                stringResource(R.string.transfer_importPasswordTitle), onClose,
                confirm = {
                    DialogButton(stringResource(R.string.transfer_import)) {
                        if (password.isEmpty()) return@DialogButton
                        error = null
                        import(s.uri, password)
                    }
                },
                dismiss = cancel,
            ) {
                Column {
                    AuthTextField(password, { password = it }, stringResource(R.string.transfer_passwordHint), password = true)
                    Spacer(Modifier.height(10.dp))
                    MutedText(stringResource(R.string.transfer_importNote), fontSize = 12)
                    ErrorLine(error)
                }
            }
        }

        // ключ из пароля считается ~секунду, запись — ещё; закрыть окно в это время нельзя
        TransferStep.Working -> AppDialog(
            stringResource(R.string.transfer_title), onDismiss = {}, confirm = {},
            properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(24.dp), color = LocalAppColors.current.primary, strokeWidth = 2.dp)
                Spacer(Modifier.width(16.dp))
                Text(stringResource(R.string.transfer_working), color = LocalAppColors.current.textPrimary)
            }
        }
    }
}

@Composable
private fun TransferAction(text: String, onClick: () -> Unit) {
    Text(
        text,
        color = LocalAppColors.current.primary,
        fontSize = 17.sp,
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 12.dp),
    )
}

private fun readLimited(context: Context, uri: Uri): ByteArray {
    val input = context.contentResolver.openInputStream(uri) ?: throw IOException("no input stream")
    return input.use {
        val out = java.io.ByteArrayOutputStream()
        val chunk = ByteArray(64 * 1024)
        while (true) {
            val n = it.read(chunk)
            if (n < 0) break
            out.write(chunk, 0, n)
            if (out.size() > MAX_FILE_BYTES) throw BackupException.NotABackup()
        }
        out.toByteArray()
    }
}

private fun Context.backupErrorText(e: Exception): String = when (e) {
    is BackupException.NotABackup -> getString(R.string.transfer_errorNotBackup)
    is BackupException.UnsupportedVersion -> getString(R.string.transfer_errorVersion)
    is BackupException.WrongPassword -> getString(R.string.transfer_errorPassword)
    is BackupException.Corrupted -> getString(R.string.transfer_errorCorrupted)
    is BackupException.WrongAccount -> getString(R.string.transfer_errorAccount, e.ownerLogin)
    // нет доступа к файлу, не хватило места и т.п.
    else -> getString(R.string.transfer_errorFile)
}
