package top.rootu.dddplayer.ui

import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.edit
import top.rootu.dddplayer.R
import top.rootu.dddplayer.utils.CardboardParamsParser

class VrConfigActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // UI не нужен, сразу обрабатываем Intent
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        val data = intent?.data

        if (data != null && data.host in listOf("google.com", "www.google.com") && data.path?.startsWith("/cardboard/cfg") == true) {
            val profile = CardboardParamsParser.parse(data)
            if (profile != null) {
                showProfileDialog(profile)
            } else {
                showErrorDialog()
            }
        } else {
            finish()
        }
    }

    private fun saveProfile(profile: top.rootu.dddplayer.utils.CardboardProfile) {
        val prefs = getSharedPreferences("global_prefs", MODE_PRIVATE)
        prefs.edit {
            putFloat("vr_k1", profile.k1)
            putFloat("vr_k2", profile.k2)
            // Можно сохранить IPD, если нужно использовать его как базу для screenSeparation
            // putFloat("vr_ipd", profile.interLensDistance)
        }
    }

    private fun showProfileDialog(profile: top.rootu.dddplayer.utils.CardboardProfile) {
        AlertDialog.Builder(this)
            .setTitle(R.string.vr_config_title)
            .setMessage(getString(R.string.vr_config_success, profile.k1, profile.k2))
            .setNegativeButton(android.R.string.cancel) { _, _ -> finish() }
            .setPositiveButton(android.R.string.ok) { _, _ ->
                saveProfile(profile)
                finish()
            }
            .setOnDismissListener {
                finish()
            }
            .show()
    }

    private fun showErrorDialog() {
        AlertDialog.Builder(this)
            .setTitle(R.string.vr_config_title)
            .setMessage(R.string.vr_config_error)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                finish()
            }
            .setOnDismissListener {
                finish()
            }
            .show()
    }
}