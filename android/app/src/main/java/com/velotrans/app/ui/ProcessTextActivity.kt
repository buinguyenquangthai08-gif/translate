package com.velotrans.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.velotrans.app.R
import com.velotrans.app.VeloApp
import com.velotrans.app.databinding.ActivityProcessTextBinding
import kotlinx.coroutines.launch

/**
 * Transparent native ACTION_PROCESS_TEXT popup ("Dịch (VeloTrans)") triggered from any app's
 * system highlight menu (Chrome, Telegram, Messenger, PDF readers, etc.).
 */
class ProcessTextActivity : AppCompatActivity() {

    private lateinit var binding: ActivityProcessTextBinding
    private val container by lazy { (application as VeloApp).container }
    private var translatedText = ""
    private var detectedLang = "vi"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityProcessTextBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val selected = intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()?.trim().orEmpty()
        if (selected.isEmpty()) {
            finish()
            return
        }

        binding.tvSourceText.text = selected
        binding.rootScrim.setOnClickListener { finish() }
        binding.cardPopup.setOnClickListener { /* swallow click inside card */ }
        binding.btnClose.setOnClickListener { finish() }

        binding.btnCopyResult.setOnClickListener {
            if (translatedText.isNotBlank()) {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("VeloTrans", translatedText))
                Toast.makeText(this, getString(R.string.copied), Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnTts.setOnClickListener {
            if (translatedText.isNotBlank()) {
                container.ttsHelper.speak(translatedText, container.prefs.effectiveTargetLang())
            }
        }

        lifecycleScope.launch {
            try {
                val res = container.nativeBridge.translateText(selected, saveToHistory = true)
                translatedText = res.translated
                detectedLang = res.detectedLang
                val cacheTag = if (res.fromCache) " • CACHE" else ""
                binding.tvHeader.text =
                    "VeloTrans • ${res.detectedLang.uppercase()} → ${res.targetLang.uppercase()}$cacheTag"
                binding.tvResultText.text = res.translated
            } catch (_: Exception) {
                binding.tvResultText.text = getString(R.string.error_network)
            }
        }
    }
}
