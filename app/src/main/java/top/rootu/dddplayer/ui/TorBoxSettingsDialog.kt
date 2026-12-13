package top.rootu.dddplayer.ui

import android.app.Dialog
import android.content.ClipboardManager
import android.content.Context
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.Toast
import androidx.appcompat.widget.SwitchCompat
import androidx.core.view.isVisible
import androidx.lifecycle.LifecycleCoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.rootu.dddplayer.R
import top.rootu.dddplayer.data.SettingsRepository
import top.rootu.dddplayer.logic.TorBoxUserInfo
import top.rootu.dddplayer.player.TorBoxClient

/**
 * Shared dialog for connecting, updating, or disconnecting a TorBox API key
 * and toggling TorBox torrent routing. Used from both Home and Global Settings.
 */
object TorBoxSettingsDialog {

    fun show(
        context: Context,
        scope: LifecycleCoroutineScope,
        repository: SettingsRepository,
        onSaved: (apiKey: String, openTorrents: Boolean, user: TorBoxUserInfo) -> Unit,
        onDisconnected: () -> Unit
    ) {
        val dialog = Dialog(context, R.style.Theme_App_Dialog)
        dialog.setContentView(R.layout.dialog_torbox_settings)
        DialogFit.fit(dialog)
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)

        val editKey = dialog.findViewById<EditText>(R.id.edit_torbox_api_key)
        val btnPaste = dialog.findViewById<Button>(R.id.btn_paste)
        val itemOpenTorrents = dialog.findViewById<View>(R.id.item_dialog_torbox_open_torrents)
        val switchOpenTorrents = dialog.findViewById<SwitchCompat>(R.id.switch_dialog_torbox_open_torrents)
        val progress = dialog.findViewById<ProgressBar>(R.id.torbox_progress)
        val btnDisconnect = dialog.findViewById<Button>(R.id.btn_disconnect)
        val btnCancel = dialog.findViewById<Button>(R.id.btn_cancel)
        val btnSave = dialog.findViewById<Button>(R.id.btn_save)

        val existingKey = repository.getTorBoxApiKey()
        editKey.setText(existingKey)
        if (existingKey.isNotEmpty()) editKey.setSelection(existingKey.length)
        switchOpenTorrents.isChecked = repository.isTorBoxOpenTorrentsEnabled()
        btnDisconnect.isVisible = existingKey.isNotEmpty()
        btnSave.setText(if (existingKey.isEmpty()) R.string.torbox_connect else R.string.save)

        var validateJob: Job? = null
        dialog.setOnDismissListener { validateJob?.cancel() }

        fun setBusy(busy: Boolean) {
            progress.isVisible = busy
            editKey.isEnabled = !busy
            btnPaste.isEnabled = !busy
            itemOpenTorrents.isEnabled = !busy
            btnDisconnect.isEnabled = !busy
            btnSave.isEnabled = !busy
        }

        itemOpenTorrents.setOnClickListener {
            switchOpenTorrents.isChecked = !switchOpenTorrents.isChecked
        }

        btnPaste.setOnClickListener {
            val clip = (context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager)?.primaryClip
            val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString()?.trim().orEmpty()
            if (text.isNotEmpty()) {
                editKey.setText(text)
                editKey.setSelection(text.length)
            }
        }

        btnDisconnect.setOnClickListener {
            repository.setTorBoxApiKey("")
            TorBoxClient.clearCache()
            dialog.dismiss()
            Toast.makeText(context, R.string.torbox_disconnected, Toast.LENGTH_SHORT).show()
            onDisconnected()
        }

        btnCancel.setOnClickListener { dialog.dismiss() }

        btnSave.setOnClickListener {
            val apiKey = editKey.text.toString().trim()
            if (apiKey.isEmpty()) {
                Toast.makeText(context, R.string.torbox_api_key_empty, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val openTorrents = switchOpenTorrents.isChecked
            setBusy(true)
            validateJob?.cancel()
            validateJob = scope.launch {
                val result = withContext(Dispatchers.IO) {
                    runCatching { TorBoxClient.validateApiKey(apiKey) }
                }
                if (!dialog.isShowing) return@launch
                setBusy(false)
                result.onSuccess { user ->
                    repository.setTorBoxApiKey(apiKey)
                    repository.setTorBoxOpenTorrentsEnabled(openTorrents)
                    TorBoxClient.clearCache()
                    dialog.dismiss()
                    val msg = if (user.email.isNotBlank()) {
                        context.getString(R.string.torbox_connected_as, user.email)
                    } else {
                        context.getString(R.string.torbox_connected)
                    }
                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                    onSaved(apiKey, openTorrents, user)
                }.onFailure { err ->
                    val message = err.message ?: err.javaClass.simpleName
                    Toast.makeText(context, context.getString(R.string.torbox_error, message), Toast.LENGTH_LONG).show()
                }
            }
        }

        editKey.setOnEditorActionListener { _, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_DONE ||
                (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            ) {
                btnSave.performClick()
                true
            } else false
        }

        dialog.show()
        editKey.requestFocus()
    }
}
