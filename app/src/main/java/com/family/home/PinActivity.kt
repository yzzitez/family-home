package com.family.home

import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.family.home.data.ConfigRepository
import java.security.MessageDigest

/**
 * 4 位 PIN。首次进入时直接让你设定，之后校验。
 * PIN 只存 SHA-256，不存明文。
 */
class PinActivity : AppCompatActivity() {

    private lateinit var config: ConfigRepository
    private lateinit var input: EditText
    private lateinit var error: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_pin)

        config = ConfigRepository.get(this)
        input = findViewById(R.id.pinInput)
        error = findViewById(R.id.pinError)
        val title = findViewById<TextView>(R.id.pinTitle)

        if (config.pinHash.isEmpty()) {
            title.text = getString(R.string.pin_set_title)
        }

        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (s?.length == 4) verify(s.toString())
            }
        })
    }

    private fun verify(pin: String) {
        val hash = sha256(pin)
        if (config.pinHash.isEmpty()) {
            config.pinHash = hash
            enterSettings()
            return
        }
        if (hash == config.pinHash) {
            enterSettings()
        } else {
            error.visibility = TextView.VISIBLE
            error.text = getString(R.string.pin_wrong)
            input.setText("")
        }
    }

    private fun enterSettings() {
        startActivity(Intent(this, SettingsActivity::class.java))
        finish()
    }

    private fun sha256(s: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(s.toByteArray())
            .joinToString("") { "%02x".format(it) }
}
